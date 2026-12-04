package vkauth

import (
	"context"
	"crypto/sha1"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	neturl "net/url"
	"os"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	fhttp "github.com/bogdanfinn/fhttp"
	"github.com/google/uuid"

	"github.com/LiTarPc/fturn-core/internal/logx"
	"github.com/LiTarPc/fturn-core/internal/provider/vk/internal/browserprofile"
	"github.com/LiTarPc/fturn-core/internal/provider/vk/internal/captcha"
	"github.com/LiTarPc/fturn-core/internal/provider/vk/internal/personanet"
)

// Режим аккаунта VK (после 02.12.2026 анонимный вход закрыт). Ядро работает
// от **веб-сессии** аккаунта (cookies + UA, которые приложение снимает со
// своего WebView после входа пользователя) — подход free-turn-proxy 5.0.0.
// Файл сессии перечитывается при каждом join: повторный вход = перезаписать
// файл, без рестарта процесса.
//
// Цепочка получения TURN-кредов:
//  1. login.vk.ru ?act=web_token + Cookie - web-токен сессии (короткоживущий,
//     именно его VK выдал взамен OAuth-токена);
//  2. api.vk.ru method/execute API.messages.getCallToken - токен звонка;
//  3. OK auth.anonymLogin, session_data версии 3 с auth_token - session_key;
//  4. OK vchat.joinConversationByLink - в ответе turn_server.
//
// У каждой ссылки свои квоты VK: до 10 TURN-релей на ссылку, поэтому все
// потоки одного линка делят ОДИН join (одна сессия звонка), а не делают
// по входу на поток.
const okAppKey = "CGMMEJLGDIHBABABA"

// Эндпоинты — var (а не const), чтобы тесты указывали их на фейковый
// HTTP-клиент; в проде значения не меняются.
var (
	//nolint:gosec // публичные endpoint'ы VK/OK
	webTokenURL   = "https://login.vk.ru/?act=web_token"
	vkExecuteURL  = "https://api.vk.ru/method/execute"
	defaultOKBase = "https://calls.okcdn.ru"
)

// Протухшие производные токены цепочки: каждый — повод для каскадного
// обновления следующего звена, а не для повторного входа.
var (
	errSessionExpired = errors.New("vk: web session expired, login required")
	errWebTokenStale  = errors.New("vk: web token stale")
	errCallTokenStale = errors.New("vk: call token stale")
	errOKSessionStale = errors.New("vk: OK session stale")
)

const (

	// TURN-креды из сессии живут ~9 минут - обновляем раньше.
	accountCredsTTL = 9 * time.Minute

	// Между входами в разные ссылки, чтобы не выстреливать десять
	// getCallToken одновременно.
	accountJoinJitterMinMs = 150
	accountJoinJitterMaxMs = 450

	// Каскад протухших производных токенов (web_token -> call token ->
	// OK session -> join): сколько раундов обновлений пробовать.
	maxCascadeAttempts = 4

	// Rate limit VK (http 429 / error_code 6, 29): ждём, повторный вход
	// не нужен.
	rateLimitBackoff = 30 * time.Second

	//nolint:gosec // app_id приложения VK Calls (публичная константа протокола)
	vkWebTokenAppID = "6287487"

	maxResponseBytes = 1 << 20
)

// VKSessionData - веб-сессия VK: cookies и UA WebView приложения. Файл
// (vk-session.json в filesDir приложения) - источник правды: приложение
// пишет его после входа, ядро перечитывает при каждом join и обновляет
// само при ротации куки VK.
type VKSessionData struct {
	Cookies   string `json:"cookies"`
	UserAgent string `json:"ua,omitempty"`
}

// httpDoer - HTTP-клиент с браузерным TLS-отпечатком (personanet/tls-client).
// Интерфейс, чтобы тесты подменяли клиента.
type httpDoer interface {
	Do(req *fhttp.Request) (*fhttp.Response, error)
	CloseIdleConnections()
}

// vkAccountMode - состояние аккаунт-режима: где взять сессию, производные
// токены цепочки и кеш join-ов по ссылкам.
type vkAccountMode struct {
	sessionFile string
	seed        string
	profile     browserprofile.Profile
	dialer      net.Dialer
	log         logx.Logger
	newClient   func() (httpDoer, error)

	mu    sync.Mutex
	joins map[string]*vkAccountJoin

	// fetchMu сериализует каскад цепочки между ссылками (общие токены).
	fetchMu sync.Mutex

	clientMu sync.Mutex
	http     httpDoer

	stateMu sync.Mutex
	// lastSeenHash - хеш куки, по которым выпущены производные токены.
	// Сессия в файле изменилась (повторный вход/ротация) -> токены сбросить.
	lastSeenHash string
	// rejectedHash - хеш сессии, которую VK отклонил. Пока файл несёт те же
	// куки, сессию считаем отсутствующей: иначе приложение зациклится,
	// перезаписывая те же протухшие куки со своего WebView.
	rejectedHash string
	webToken     string
	callToken    string
	okSessionKey string

	// Объявление «нужен вход в VK» не чаще раза в минуту: ретраи
	// всех потоков ссылки бьют в один и тот же отсутствующий файл.
	lastAuthRequiredAnnounce atomic.Int64
	backoffUntil             atomic.Int64
}

// vkAccountJoin - TURN-креды одного звонка (ссылки), общие для всех
// его потоков.
type vkAccountJoin struct {
	mu        sync.Mutex
	user      string
	pass      string
	addrs     []string
	expiresAt time.Time
}

type vkAccountJoinSnapshot struct {
	user      string
	pass      string
	addrs     []string
	expiresAt time.Time
}

func (j *vkAccountJoin) snapshot() vkAccountJoinSnapshot {
	return vkAccountJoinSnapshot{
		user:      j.user,
		pass:      j.pass,
		addrs:     append([]string(nil), j.addrs...),
		expiresAt: j.expiresAt,
	}
}

func newVKAccountMode(
	sessionFile, seed string,
	profile browserprofile.Profile,
	dialer net.Dialer,
	log logx.Logger,
) *vkAccountMode {
	return &vkAccountMode{
		sessionFile: sessionFile,
		seed:        seed,
		profile:     profile,
		dialer:      dialer,
		log:         log,
		newClient: func() (httpDoer, error) {
			// jar = nil: куки ведёт вызывающий (заголовок Cookie),
			// как в референсе.
			c, err := personanet.NewClient(profile, dialer, nil)
			if err != nil {
				return nil, err
			}
			return c, nil
		},
		joins: make(map[string]*vkAccountJoin),
	}
}

func (a *vkAccountMode) joinFor(link string) *vkAccountJoin {
	a.mu.Lock()
	defer a.mu.Unlock()
	j, ok := a.joins[link]
	if !ok {
		j = &vkAccountJoin{}
		a.joins[link] = j
	}
	return j
}

// currentSession - сессия из файла на момент join.
func (a *vkAccountMode) currentSession() VKSessionData {
	if a.sessionFile == "" {
		return VKSessionData{}
	}
	b, err := os.ReadFile(a.sessionFile) //nolint:gosec // путь задаёт приложение
	if err != nil {
		return VKSessionData{}
	}
	s, err := ParseSessionInput(string(b))
	if err != nil {
		return VKSessionData{}
	}
	return s
}

// acceptSession - сессия с учётом сторожей: отклонённую VK сессию
// (те же куки, что уже отработали отказ) считаем отсутствующей; при
// смене сессии сбрасываем производные токены.
func (a *vkAccountMode) acceptSession() VKSessionData {
	sess := a.currentSession()
	sum := sessionCookiesHash(sess.Cookies)
	a.stateMu.Lock()
	defer a.stateMu.Unlock()
	if strings.TrimSpace(sess.Cookies) == "" {
		if a.lastSeenHash != "" {
			a.lastSeenHash = ""
			a.webToken = ""
			a.callToken = ""
			a.okSessionKey = ""
		}
		return VKSessionData{}
	}
	if sum == a.rejectedHash {
		return VKSessionData{}
	}
	if a.lastSeenHash != "" && sum != a.lastSeenHash {
		a.webToken = ""
		a.callToken = ""
		a.okSessionKey = ""
	}
	a.lastSeenHash = sum
	return sess
}

// invalidateSession - сессию отклонил login.vk.ru: запоминаем хеш
// отклонённого содержимого (не зациклиться на тех же куках), чистим
// производные токены и удаляем файл - приложение получит
// VK_AUTH_REQUIRED и предложит повторный вход.
func (a *vkAccountMode) invalidateSession() {
	a.stateMu.Lock()
	if s := a.currentSession(); strings.TrimSpace(s.Cookies) != "" {
		a.rejectedHash = sessionCookiesHash(s.Cookies)
	}
	a.webToken = ""
	a.callToken = ""
	a.okSessionKey = ""
	a.lastSeenHash = ""
	a.stateMu.Unlock()
	if a.sessionFile != "" {
		_ = os.Remove(a.sessionFile)
	}
}

func (a *vkAccountMode) setWebToken(tok string) {
	a.stateMu.Lock()
	a.webToken = tok
	a.stateMu.Unlock()
}

func (a *vkAccountMode) setCallToken(tok string) {
	a.stateMu.Lock()
	a.callToken = tok
	a.stateMu.Unlock()
}

func (a *vkAccountMode) clearWebToken() {
	a.stateMu.Lock()
	a.webToken = ""
	a.callToken = ""
	a.okSessionKey = ""
	a.stateMu.Unlock()
}

func (a *vkAccountMode) clearCallToken() {
	a.stateMu.Lock()
	a.callToken = ""
	a.okSessionKey = ""
	a.stateMu.Unlock()
}

func (a *vkAccountMode) clearOKSession() {
	a.stateMu.Lock()
	a.okSessionKey = ""
	a.stateMu.Unlock()
}

// mergeRotatedCookies - Set-Cookie ротация от login.vk.ru (VK крутит
// remixsid прямо на шаге web_token): сливаем в файл, иначе он устареет
// через минуту. Запускается с удержанным fetchMu.
func (a *vkAccountMode) mergeRotatedCookies(setCookies []*fhttp.Cookie, base VKSessionData) {
	if len(setCookies) == 0 || a.sessionFile == "" {
		return
	}
	// Файл могли перезаписать во время join (повторный вход из приложения):
	// ротация производных от старой сессии в этот случай не применима.
	cur := a.currentSession()
	if cur.Cookies != base.Cookies {
		return
	}
	store := newCookieStore(cur.Cookies)
	if !store.merge(setCookies, time.Now()) {
		return
	}
	updated := VKSessionData{Cookies: store.header(), UserAgent: cur.UserAgent}
	if !saveSessionFile(a.sessionFile, updated) {
		a.log.Warnf("[VK Auth] не удалось сохранить ротированную сессию VK (%s)", a.sessionFile)
		return
	}
	a.log.Debugf("[VK Auth] слияние ротированных куки VK - файл сессии обновлён")
}

func (a *vkAccountMode) ensureClient() (httpDoer, error) {
	a.clientMu.Lock()
	defer a.clientMu.Unlock()
	if a.http != nil {
		return a.http, nil
	}
	c, err := a.newClient()
	if err != nil {
		return nil, err
	}
	a.http = c
	return c, nil
}

func (a *vkAccountMode) resetClient() {
	a.clientMu.Lock()
	defer a.clientMu.Unlock()
	if a.http != nil {
		a.http.CloseIdleConnections()
		a.http = nil
	}
}

// announceAuthRequired сообщает приложению, что нужен вход в VK: строка
// VK_AUTH_REQUIRED|<reason> в stdout + лог. reason без секретов
// (scrubVKTokens) - строка видна в UI. Не чаще раза в минуту.
func (a *vkAccountMode) announceAuthRequired(reason string) {
	now := time.Now().Unix()
	for {
		last := a.lastAuthRequiredAnnounce.Load()
		if now-last < 60 {
			return
		}
		if a.lastAuthRequiredAnnounce.CompareAndSwap(last, now) {
			break
		}
	}
	fmt.Println("VK_AUTH_REQUIRED|" + scrubVKTokens(reason))
}

// fetchAccount возвращает TURN-креды звонка для потока streamID: из общего
// кеша ссылки, а при истечении - через цепочку веб-сессии (один join на
// ссылку).
func (c *Client) fetchAccount(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	a := c.account
	j := a.joinFor(link)

	j.mu.Lock()
	// Блокируем сразу (не RLock): при просрочке вход делаем под той же
	// блокировкой, чтобы все потоки ссылки дождались одного join, а не
	// устроили гонок на квоту VK.
	if time.Now().Before(j.expiresAt) && len(j.addrs) > 0 {
		cached := j.snapshot()
		j.mu.Unlock()
		c.log.Debugf("[STREAM %d] [VK Auth] account mode: cached join (expires in %v, server=%s)",
			streamID, time.Until(cached.expiresAt).Round(time.Second), cached.addrs[0])
		return cached.user, cached.pass, orderAddrs(cached.addrs, streamID), nil
	}
	if time.Now().Unix() < a.backoffUntil.Load() {
		j.mu.Unlock()
		return "", "", nil, ErrVKRateLimit
	}
	sess := a.acceptSession()
	if strings.TrimSpace(sess.Cookies) == "" {
		j.mu.Unlock()
		a.announceAuthRequired("веб-сессия VK не задана (файл vk-session.json пуст или отсутствует)")
		c.log.Errorf("[STREAM %d] [VK Auth] account mode: no VK web session (-vk-auth-file: приложение пишет его после входа)", streamID)
		return "", "", nil, ErrVkAuthRequired
	}

	if err := vkDelayRandom(ctx, accountJoinJitterMinMs, accountJoinJitterMaxMs); err != nil {
		j.mu.Unlock()
		return "", "", nil, err
	}

	started := time.Now()
	a.fetchMu.Lock()
	user, pass, addrs, err := c.accountJoinSession(ctx, link, sess, streamID)
	a.fetchMu.Unlock()
	if err != nil {
		j.mu.Unlock()
		if errors.Is(err, errSessionExpired) {
			a.invalidateSession()
			a.announceAuthRequired("веб-сессия VK просрочена - нужен повторный вход")
			c.log.Errorf("[STREAM %d] [VK Auth] account mode: VK web session expired - login required", streamID)
			return "", "", nil, ErrVkAuthRequired
		}
		if errors.Is(err, ErrVKRateLimit) {
			a.backoffUntil.Store(time.Now().Add(rateLimitBackoff).Unix())
			c.log.Warnf("[STREAM %d] [VK Auth] account mode: VK rate limit, backoff %v", streamID, rateLimitBackoff)
		}
		return "", "", nil, err
	}

	j.user, j.pass, j.addrs, j.expiresAt = user, pass, addrs, time.Now().Add(accountCredsTTL)
	joined := j.snapshot()
	j.mu.Unlock()
	c.log.Infof("[STREAM %d] [VK Auth] account mode: joined %s… in %v (urls=%d)",
		streamID, link[:min(6, len(link))], time.Since(started).Round(time.Millisecond), len(joined.addrs))
	return user, pass, orderAddrs(addrs, streamID), nil
}

// accountJoinSession - цепочка по веб-сессии (как в free-turn-proxy 5.0.0).
// Протухшие производные токены обновляются каскадом: не более
// maxCascadeAttempts раундов.
func (c *Client) accountJoinSession(ctx context.Context, link string, sess VKSessionData, streamID int) (string, string, []string, error) {
	a := c.account
	var lastErr error
	for attempt := range maxCascadeAttempts {
		if err := ctx.Err(); err != nil {
			return "", "", nil, err
		}
		client, err := a.ensureClient()
		if err != nil {
			return "", "", nil, fmt.Errorf("init tls client: %w", err)
		}

		ua, err := a.ensureOKSession(ctx, client, link, sess)
		if err != nil {
			if errors.Is(err, errWebTokenStale) {
				a.clearWebToken()
				lastErr = err
				continue
			}
			if errors.Is(err, errCallTokenStale) {
				a.clearCallToken()
				lastErr = err
				continue
			}
			if ctx.Err() == nil && !isTerminalVKError(err) {
				a.resetClient()
			}
			return "", "", nil, err
		}

		user, pass, addrs, err := accountJoinByLink(ctx, client, a.profile, defaultOKBase+"/fb.do", link, a.okSessionKeySnapshot(), ua)
		if err == nil {
			c.log.Debugf("[STREAM %d] [VK Auth] TURN creds acquired (servers=%d, ttl=%s)",
				streamID, len(addrs), accountCredsTTL)
			return user, pass, addrs, nil
		}
		lastErr = err
		if errors.Is(err, errOKSessionStale) && attempt < maxCascadeAttempts-1 {
			c.log.Debugf("[STREAM %d] [VK Auth] OK session stale, refreshing", streamID)
			a.clearOKSession()
			continue
		}
		if ctx.Err() == nil && !isTerminalVKError(err) {
			a.resetClient()
		}
		return "", "", nil, err
	}
	return "", "", nil, lastErr
}

// ensureOKSession выводит производные токены сессии (web_token -> call
// token -> OK session) и возвращает UA для запросов (UA сессии; пустая
// строка - постФорма сама возьмёт UA персоны).
func (a *vkAccountMode) ensureOKSession(ctx context.Context, client httpDoer, link string, sess VKSessionData) (string, error) {
	ua := sanitizeUA(sess.UserAgent)

	a.stateMu.Lock()
	webToken := a.webToken
	a.stateMu.Unlock()
	if webToken == "" {
		tok, setCookies, err := mintWebToken(ctx, client, a.profile, ua, sess.Cookies)
		if err != nil {
			return "", err
		}
		a.setWebToken(tok)
		if len(setCookies) > 0 {
			a.mergeRotatedCookies(setCookies, sess)
		}
		a.stateMu.Lock()
		webToken = a.webToken
		a.stateMu.Unlock()
	}

	a.stateMu.Lock()
	callToken := a.callToken
	a.stateMu.Unlock()
	if callToken == "" {
		tok, err := fetchCallToken(ctx, client, a.profile, ua, webToken)
		if err != nil {
			return "", err
		}
		a.setCallToken(tok)
		callToken = tok
	}

	a.stateMu.Lock()
	okKey := a.okSessionKey
	a.stateMu.Unlock()
	if okKey == "" {
		sk, err := accountOKLogin(ctx, client, a.profile, defaultOKBase+"/fb.do",
			accountDeviceID(a.seed, link), callToken, ua)
		if err != nil {
			return "", fmt.Errorf("anonymLogin: %w", err)
		}
		a.stateMu.Lock()
		a.okSessionKey = sk
		a.stateMu.Unlock()
	}
	return ua, nil
}

func (a *vkAccountMode) okSessionKeySnapshot() string {
	a.stateMu.Lock()
	defer a.stateMu.Unlock()
	return a.okSessionKey
}

// --- шаги цепочки ---

type webTokenResp struct {
	Type string `json:"type"`
	Data struct {
		AccessToken string `json:"access_token"`
	} `json:"data"`
	ErrorInfo string `json:"error_info"`
}

// postSessionForm отправляет x-www-form-urlencoded POST с отпечатком
// браузера персоны. Заголовок Cookie передаётся только при непустом
// cookies (шаг web_token на login.vk.ru) и никогда не утекает на
// api.vk.ru/okcdn.ru.
func postSessionForm(
	ctx context.Context,
	client httpDoer,
	profile browserprofile.Profile,
	ua string,
	rawURL string,
	form neturl.Values,
	cookies string,
	dst any,
) ([]*fhttp.Cookie, error) {
	parsed, err := neturl.Parse(rawURL)
	if err != nil {
		return nil, fmt.Errorf("parse URL: %w", err)
	}
	req, err := fhttp.NewRequestWithContext(ctx, fhttp.MethodPost, rawURL, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, err
	}
	req.Host = parsed.Host
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "*/*")
	req.Header.Set("Origin", "https://vk.ru")
	req.Header.Set("Referer", "https://vk.ru/")
	fetchSite := "same-site"
	if !isVKHost(parsed.Hostname()) {
		fetchSite = "cross-site"
	}
	req.Header.Set("Sec-Fetch-Site", fetchSite)
	req.Header.Set("Sec-Fetch-Mode", "cors")
	req.Header.Set("Sec-Fetch-Dest", "empty")
	if cookies != "" {
		req.Header.Set("Cookie", cookies)
	}
	browserprofile.ApplyFhttp(req, profile)
	if ua != "" {
		// UA сессии важнее UA персоны: куки выпущены этому браузеру.
		req.Header.Set("User-Agent", ua)
	}

	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer func() { _ = resp.Body.Close() }()

	var setCookies []*fhttp.Cookie
	if cookies != "" && isVKHost(parsed.Hostname()) {
		setCookies = filterCookiesForHost(resp.Cookies(), parsed.Hostname())
	}

	body, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes))
	if err != nil {
		return setCookies, err
	}
	if resp.StatusCode == fhttp.StatusTooManyRequests {
		return setCookies, fmt.Errorf("%w (http 429 from %s)", ErrVKRateLimit, parsed.Hostname())
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return setCookies, fmt.Errorf("HTTP %d from %s: %s",
			resp.StatusCode, parsed.Hostname(), scrubVKTokens(strings.TrimSpace(string(body))))
	}
	if err := json.Unmarshal(body, dst); err != nil {
		return setCookies, fmt.Errorf("decode response from %s: %w", parsed.Hostname(), err)
	}
	return setCookies, nil
}

// mintWebToken - шаг 1: короткоживущий web-токен сессии с login.vk.ru
// (act=web_token, app_id приложения VK Calls). Отказ (type != okay) -
// протухла сама сессия (нужен повторный вход); rate limit - отдельно.
func mintWebToken(ctx context.Context, client httpDoer, profile browserprofile.Profile, ua, cookies string) (string, []*fhttp.Cookie, error) {
	form := neturl.Values{
		"version": {"1"},
		"app_id":  {vkWebTokenAppID},
	}
	var out webTokenResp
	setCookies, err := postSessionForm(ctx, client, profile, ua, webTokenURL, form, cookies, &out)
	if err != nil {
		return "", setCookies, fmt.Errorf("web_token: %w", err)
	}
	if out.Type == "okay" && out.Data.AccessToken != "" {
		return out.Data.AccessToken, setCookies, nil
	}
	if isRateLimitText(out.ErrorInfo) {
		return "", setCookies, fmt.Errorf("%w (type=%q info=%q)", ErrVKRateLimit, out.Type, out.ErrorInfo)
	}
	return "", setCookies, fmt.Errorf("%w (type=%q info=%q)", errSessionExpired, out.Type, out.ErrorInfo)
}

// vkAPIErrorJSON - error-объект VK API в execute-ответе ({error_code,
// error_msg}).
type vkAPIErrorJSON struct {
	Code int    `json:"error_code"`
	Msg  string `json:"error_msg"`
}

type executeCallTokenResp struct {
	Response struct {
		Token string `json:"token"`
	} `json:"response"`
	Error *vkAPIErrorJSON `json:"error"`
}

// fetchCallToken - шаг 2: токен звонка через VK API (method/execute,
// без cookies - сам web-токен и есть авторизация). Коды 5/1116 =
// web-токен протух (обновить), 6/29 = rate limit.
func fetchCallToken(ctx context.Context, client httpDoer, profile browserprofile.Profile, ua, webToken string) (string, error) {
	form := neturl.Values{
		"code":         {`return API.messages.getCallToken({"env":"production"});`},
		"access_token": {webToken},
	}
	var out executeCallTokenResp
	if _, err := postSessionForm(ctx, client, profile, ua,
		vkExecuteURL+"?v="+APIVersion+"&client_id="+vkWebTokenAppID, form, "", &out); err != nil {
		return "", fmt.Errorf("getCallToken: %w", err)
	}
	if out.Error != nil {
		switch out.Error.Code {
		case 5, 1116:
			return "", fmt.Errorf("%w (code=%d)", errWebTokenStale, out.Error.Code)
		case 6, 29:
			return "", fmt.Errorf("%w (code=%d)", ErrVKRateLimit, out.Error.Code)
		default:
			return "", fmt.Errorf("getCallToken API error %d: %s", out.Error.Code, scrubVKTokens(out.Error.Msg))
		}
	}
	if out.Response.Token == "" {
		return "", fmt.Errorf("%w (empty response token)", errWebTokenStale)
	}
	return out.Response.Token, nil
}

// accountOKLogin - шаг 3: OK-сессия (auth.anonymLogin, session_data
// версии 3 с auth_token). Любая ошибка здесь означает протухший
// call token.
func accountOKLogin(ctx context.Context, client httpDoer, profile browserprofile.Profile, endpoint, deviceID, callToken, ua string) (string, error) {
	//nolint:gosec // auth_token передаётся в теле POST calls.okcdn.ru по протоколу OK SDK
	sessionData, err := json.Marshal(map[string]any{
		"version":        3,
		"device_id":      deviceID,
		"client_version": 1.1,
		"client_type":    "SDK_JS",
		"auth_token":     callToken,
	})
	if err != nil {
		return "", err
	}
	form := neturl.Values{
		"session_data":    {string(sessionData)},
		"method":          {"auth.anonymLogin"},
		"format":          {"JSON"},
		"application_key": {okAppKey},
	}
	resp, err := sessionPostMap(ctx, client, profile, ua, endpoint, form, "", isVKHost)
	if err != nil {
		return "", err
	}
	if e := parseVKAPIError(resp, "anonymLogin"); e != nil {
		if e.Code == 6 || e.Code == 29 || isRateLimitText(e.Msg) {
			return "", fmt.Errorf("%w (code=%d)", ErrVKRateLimit, e.Code)
		}
		return "", fmt.Errorf("%w (code=%d msg=%s)", errCallTokenStale, e.Code, e.Msg)
	}
	sessionKey, _ := resp["session_key"].(string)
	if sessionKey == "" {
		return "", fmt.Errorf("%w (no session_key in response)", errCallTokenStale)
	}
	return sessionKey, nil
}

// accountJoinByLink - шаг 4: вход в звонок (vchat.joinConversationByLink).
func accountJoinByLink(ctx context.Context, client httpDoer, profile browserprofile.Profile, endpoint, link, sessionKey, ua string) (string, string, []string, error) {
	form := neturl.Values{
		"joinLink":        {link},
		"isVideo":         {"false"},
		"protocolVersion": {"5"},
		"capabilities":    {"2F7F"},
		"method":          {"vchat.joinConversationByLink"},
		"format":          {"JSON"},
		"application_key": {okAppKey},
		"session_key":     {sessionKey},
	}
	resp, err := sessionPostMap(ctx, client, profile, ua, endpoint, form, "", nil)
	if err != nil {
		return "", "", nil, fmt.Errorf("vchat join: %w", err)
	}
	if e := parseVKAPIError(resp, "join"); e != nil {
		if err := classifyOKJoinError(e.Code, e.Msg); err != nil {
			return "", "", nil, err
		}
		return "", "", nil, fmt.Errorf("%w (code=%d msg=%s)", errOKSessionStale, e.Code, scrubVKTokens(e.Msg))
	}
	return parseTurnServer(resp)
}

// sessionPostMap - postSessionForm с map-ответом (шаги OK SDK).
func sessionPostMap(ctx context.Context, client httpDoer, profile browserprofile.Profile, ua, rawURL string, form neturl.Values, cookies string, _ func(string) bool) (map[string]any, error) {
	var out map[string]any
	if _, err := postSessionForm(ctx, client, profile, ua, rawURL, form, cookies, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// classifyOKJoinError - классификация ошибок OK join: rate limit /
// неверная ссылка / полный звонок отличаем от протухшей сессии
// (каскад её обновит, а это - терминально для потока).
func classifyOKJoinError(code int, msg string) error {
	if code == 102 || code == 103 {
		return fmt.Errorf("%w (code=%d)", errOKSessionStale, code)
	}
	low := strings.ToLower(msg)
	switch {
	case strings.Contains(low, "session"):
		return fmt.Errorf("%w (code=%d msg=%s)", errOKSessionStale, code, msg)
	case isRateLimitText(low):
		return fmt.Errorf("%w (code=%d msg=%s)", ErrVKRateLimit, code, msg)
	case strings.Contains(low, "not_found") || strings.Contains(low, "not found") ||
		strings.Contains(low, "not valid") || strings.Contains(low, "invalid"):
		return fmt.Errorf("%w (code=%d msg=%s)", ErrInvalidJoinLink, code, msg)
	case strings.Contains(low, "full") || strings.Contains(low, "limit"):
		return fmt.Errorf("%w (code=%d msg=%s)", ErrCallFull, code, msg)
	default:
		return nil
	}
}

func isRateLimitText(s string) bool {
	low := strings.ToLower(s)
	return strings.Contains(low, "rate") || strings.Contains(low, "flood") ||
		strings.Contains(low, "too_many") || strings.Contains(low, "too many")
}

// isTerminalVKError - ошибки, при которых не имеет смысла сбрасывать
// HTTP-клиент (проблема не в соединении).
func isTerminalVKError(err error) bool {
	return errors.Is(err, ErrInvalidJoinLink) ||
		errors.Is(err, ErrCallFull) ||
		errors.Is(err, ErrVkAuthRequired) ||
		errors.Is(err, errSessionExpired) ||
		errors.Is(err, ErrVKRateLimit)
}

// --- кук сессии (store, парсинг, файл) ---

// ErrInvalidCookies - пустая строка кук или без пар name=value.
var ErrInvalidCookies = errors.New("vk: empty or invalid cookies")

type cookieEntry struct {
	name  string
	value string
}

// cookieStore хранит плоский упорядоченный набор кук VK и применяет
// Set-Cookie ротацию.
type cookieStore struct {
	entries []cookieEntry
	index   map[string]int
}

func newCookieStore(raw string) *cookieStore {
	s := &cookieStore{index: make(map[string]int)}
	s.setAll(raw)
	return s
}

func (s *cookieStore) setAll(raw string) {
	s.entries = s.entries[:0]
	clear(s.index)
	raw = stripCookiePrefix(raw)
	for part := range strings.SplitSeq(raw, ";") {
		name, val, ok := parseCookiePair(part)
		if !ok {
			continue
		}
		if idx, exists := s.index[name]; exists {
			s.entries[idx].value = val
			continue
		}
		s.index[name] = len(s.entries)
		s.entries = append(s.entries, cookieEntry{name: name, value: val})
	}
}

func (s *cookieStore) empty() bool { return len(s.entries) == 0 }

func (s *cookieStore) clear() {
	s.entries = s.entries[:0]
	clear(s.index)
}

func (s *cookieStore) header() string {
	if len(s.entries) == 0 {
		return ""
	}
	var b strings.Builder
	for i, e := range s.entries {
		if i > 0 {
			b.WriteString("; ")
		}
		b.WriteString(e.name)
		b.WriteByte('=')
		b.WriteString(e.value)
	}
	return b.String()
}

// merge применяет Set-Cookie от VK: удаляет истёкшие/DELETED куки и
// обновляет изменённые. Возвращает true, если что-то изменилось.
func (s *cookieStore) merge(cookies []*fhttp.Cookie, now time.Time) bool {
	if len(cookies) == 0 {
		return false
	}
	changed := false
	for _, c := range cookies {
		if c == nil || c.Name == "" {
			continue
		}
		if isCookieExpired(c, now) {
			if s.delete(c.Name) {
				changed = true
			}
			continue
		}
		if idx, exists := s.index[c.Name]; exists {
			if s.entries[idx].value != c.Value {
				s.entries[idx].value = c.Value
				changed = true
			}
			continue
		}
		s.index[c.Name] = len(s.entries)
		s.entries = append(s.entries, cookieEntry{name: c.Name, value: c.Value})
		changed = true
	}
	return changed
}

func (s *cookieStore) delete(name string) bool {
	idx, exists := s.index[name]
	if !exists {
		return false
	}
	s.entries = append(s.entries[:idx], s.entries[idx+1:]...)
	delete(s.index, name)
	for i := idx; i < len(s.entries); i++ {
		s.index[s.entries[i].name] = i
	}
	return true
}

func isCookieExpired(c *fhttp.Cookie, now time.Time) bool {
	if c.MaxAge < 0 {
		return true
	}
	if !c.Expires.IsZero() && !c.Expires.After(now) {
		return true
	}
	return strings.EqualFold(c.Value, "DELETED")
}

func cookieMatchesHostPath(c *fhttp.Cookie, host string) bool {
	if c == nil || c.Name == "" {
		return false
	}
	if c.Path != "" && c.Path != "/" {
		return false
	}
	dom := strings.ToLower(strings.TrimPrefix(strings.TrimSpace(c.Domain), "."))
	if dom == "" {
		return true
	}
	h := strings.ToLower(strings.TrimSpace(host))
	if h == "" {
		return true
	}
	return h == dom || strings.HasSuffix(h, "."+dom)
}

func filterCookiesForHost(cookies []*fhttp.Cookie, host string) []*fhttp.Cookie {
	if len(cookies) == 0 {
		return nil
	}
	out := make([]*fhttp.Cookie, 0, len(cookies))
	for _, c := range cookies {
		if cookieMatchesHostPath(c, host) {
			out = append(out, c)
		}
	}
	return out
}

func sanitizeUA(ua string) string {
	ua = strings.TrimSpace(ua)
	if strings.ContainsAny(ua, "\r\n") {
		return ""
	}
	return ua
}

func isVKHost(host string) bool {
	host = strings.ToLower(strings.TrimSpace(host))
	return host == "vk.ru" || strings.HasSuffix(host, ".vk.ru") ||
		host == "vk.com" || strings.HasSuffix(host, ".vk.com")
}

func stripCookiePrefix(raw string) string {
	s := strings.TrimSpace(raw)
	if len(s) >= len("cookie:") && strings.EqualFold(s[:len("cookie:")], "cookie:") {
		s = strings.TrimSpace(s[len("cookie:"):])
	}
	return s
}

func parseCookiePair(part string) (name, val string, ok bool) {
	part = strings.TrimSpace(part)
	if part == "" {
		return "", "", false
	}
	name, val, ok = strings.Cut(part, "=")
	if !ok {
		return "", "", false
	}
	name = strings.TrimSpace(name)
	val = strings.TrimSpace(val)
	if name == "" || strings.ContainsAny(name, "\r\n") || strings.ContainsAny(val, "\r\n") {
		return "", "", false
	}
	return name, val, true
}

// ParseSessionInput принимает либо JSON vk-session.json, либо сырую строку
// Cookie (удобно для CLI).
func ParseSessionInput(raw string) (VKSessionData, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return VKSessionData{}, ErrInvalidCookies
	}
	var data VKSessionData
	if strings.HasPrefix(trimmed, "{") {
		if err := json.Unmarshal([]byte(trimmed), &data); err != nil {
			return VKSessionData{}, ErrInvalidCookies
		}
	} else {
		data.Cookies = trimmed
	}
	store := newCookieStore(data.Cookies)
	if store.empty() {
		return VKSessionData{}, ErrInvalidCookies
	}
	data.Cookies = store.header()
	data.UserAgent = sanitizeUA(data.UserAgent)
	return data, nil
}

// saveSessionFile атомарно сохраняет сессию (tmp + rename, 0600).
func saveSessionFile(path string, s VKSessionData) bool {
	if path == "" || strings.TrimSpace(s.Cookies) == "" {
		return false
	}
	b, err := json.Marshal(s)
	if err != nil {
		return false
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return false
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return false
	}
	return true
}

func sessionCookiesHash(cookies string) string {
	sum := sha256.Sum256([]byte(cookies))
	return hex.EncodeToString(sum[:])
}

// --- общее с анонимной цепочкой ---

// vkAPIError - разобранный error-объект VK/OK API. Код берём из него, а не
// из текста, как в IsAuthError для TURN-ответов.
type vkAPIError struct {
	Source string
	Code   int
	Msg    string
}

func (e *vkAPIError) Error() string {
	return fmt.Sprintf("%s: error_code=%d %s", e.Source, e.Code, scrubVKTokens(e.Msg))
}

// parseVKAPIError - разобранный error-объект VK/OK API; nil, если ошибки
// нет. OK любит возвращать присланный session_data в тексте ошибки - токены
// вырезаются в Error().
func parseVKAPIError(resp map[string]any, source string) *vkAPIError {
	var raw map[string]any
	switch v := resp["error"].(type) {
	case map[string]any:
		raw = v
	default:
		if _, hasCode := resp["error_code"]; hasCode {
			raw = resp
		}
	}
	if raw == nil {
		return nil
	}
	code := 0
	if f, ok := raw["error_code"].(float64); ok {
		code = int(f)
	}
	msg, _ := raw["error_msg"].(string)
	return &vkAPIError{Source: source, Code: code, Msg: msg}
}

// accountDeviceID - постоянный device_id на пару «устройство + ссылка»:
// при обновлении кредов VK видит то же устройство, а не новое каждые 9 минут.
func accountDeviceID(seed, link string) string {
	h := sha1.Sum([]byte("freeturn:" + seed + ":" + link))
	return uuid.NewSHA1(uuid.NameSpaceOID, h[:]).String()
}

// scrubVKTokens вырезает длинные токены из текстов ошибок: строки уходят
// в лог приложения и видны пользователем.
var vkLongTokenRe = regexp.MustCompile(`[A-Za-z0-9_$\-]{32,}`)

func scrubVKTokens(text string) string {
	return vkLongTokenRe.ReplaceAllString(text, "<…>")
}

// parseTurnServer разбирает turn_server из ответа joinConversationByLink.
// Общий для анонимной цепочки и аккаунт-входа.
func parseTurnServer(resp map[string]any) (user, pass string, addresses []string, err error) {
	tsRaw, ok := resp["turn_server"].(map[string]any)
	if !ok {
		if msg, ok := resp["error_msg"].(string); ok && strings.Contains(msg, "error.webrtc.auth.anonym_token.outdated") {
			return "", "", nil, ErrAnonymTokenOutdated
		}
		return "", "", nil, fmt.Errorf("missing turn_server in response: response=%s", captcha.SafeResponse(resp))
	}
	user, ok = tsRaw["username"].(string)
	if !ok {
		return "", "", nil, errors.New("missing username in turn_server")
	}
	pass, ok = tsRaw["credential"].(string)
	if !ok {
		return "", "", nil, errors.New("missing credential in turn_server")
	}
	urlsRaw, ok := tsRaw["urls"].([]any)
	if !ok || len(urlsRaw) == 0 {
		return "", "", nil, errors.New("missing or empty urls in turn_server")
	}
	for _, u := range urlsRaw {
		urlStr, ok := u.(string)
		if !ok {
			continue
		}
		clean := strings.Split(urlStr, "?")[0]
		addresses = append(addresses, strings.TrimPrefix(strings.TrimPrefix(clean, "turn:"), "turns:"))
	}
	if len(addresses) == 0 {
		return "", "", nil, errors.New("no valid TURN addresses found")
	}
	return user, pass, addresses, nil
}
