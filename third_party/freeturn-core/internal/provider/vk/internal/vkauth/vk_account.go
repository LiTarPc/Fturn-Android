package vkauth

import (
	"context"
	"crypto/sha1"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"

	"github.com/LiTarPc/fturn-core/internal/provider/vk/internal/captcha"
	"github.com/LiTarPc/fturn-core/internal/randx"
)

// Режим аккаунта VK (после 02.12.2026 анонимный вход закрыт): вместо
// анонимной цепочки «login.vk.ru -> getAnonymousToken -> OK-сессия v2»
// вход в звонок делается тремя API-запросами по access_token аккаунта:
//  1. api.vk.ru messages.getCallToken - токен звонка + хост OK;
//  2. OK auth.anonymLogin, session_data версии 3 с auth_token - session_key;
//  3. OK vchat.joinConversationByLink - в ответе turn_server.
//
// У каждой ссылки свои квоты VK: до 10 TURN-релей на ссылку, поэтому все
// потоки одного линка делят ОДИН join (одна сессия звонка), а не делают
// по входу на поток.
const (
	okAppKey      = "CGMMEJLGDIHBABABA"
	defaultOKBase = "https://calls.okcdn.ru"

	// TURN-креды из аккаунт-сессии живут ~9 минут - обновляем раньше.
	accountCredsTTL = 9 * time.Minute

	// Между входами в разные ссылки, чтобы не выстреливать десять
	// getCallToken одновременно.
	accountJoinJitterMinMs = 150
	accountJoinJitterMaxMs = 450
)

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

// vkAccountMode - состояние аккаунт-режима на клиенте: где взять токен
// и кеш join-ов по ссылкам.
type vkAccountMode struct {
	tokenFile string
	fallback  string
	seed      string
	http      *http.Client

	mu    sync.Mutex
	joins map[string]*vkAccountJoin

	// Объявление «нужен вход в VK» не чаще раза в минуту: ретраи
	// всех потоков ссылки бьют в один и тот же невалидный токен.
	lastAuthRequiredAnnounce atomic.Int64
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

func newVKAccountMode(tokenFile, fallback, seed string, dialer net.Dialer) *vkAccountMode {
	if seed == "" {
		seed = randx.Hex(16)
	}
	return &vkAccountMode{
		tokenFile: tokenFile,
		fallback:  strings.TrimSpace(fallback),
		seed:      seed,
		http: &http.Client{
			Timeout: 30 * time.Second,
			Transport: &http.Transport{
				Proxy:               http.ProxyFromEnvironment,
				DialContext:         dialer.DialContext,
				ForceAttemptHTTP2:   true,
				MaxIdleConns:        16,
				IdleConnTimeout:     90 * time.Second,
				TLSHandshakeTimeout: 10 * time.Second,
			},
		},
		joins: make(map[string]*vkAccountJoin),
	}
}

// currentToken - токен на момент join: файл правды (приложение может
// обновить его после повторного входа), затем fallback из окружения.
func (a *vkAccountMode) currentToken() string {
	if a.tokenFile != "" {
		b, err := os.ReadFile(a.tokenFile)
		if err == nil {
			var f struct {
				AccessToken string `json:"access_token"`
			}
			if json.Unmarshal(b, &f) == nil && strings.TrimSpace(f.AccessToken) != "" {
				return strings.TrimSpace(f.AccessToken)
			}
		}
	}
	return a.fallback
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

// announceAuthRequired сообщает приложению, что токен VK просрочен/невалиден
// и нужен повторный вход: строка VK_AUTH_REQUIRED|<reason> в stdout + лог.
// reason без токенов (scrubVKTokens) - строка видна в UI.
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
// кеша ссылки, а при истечении - через API-вход (один на ссылку).
func (c *Client) fetchAccount(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	j := c.account.joinFor(link)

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

	token := c.account.currentToken()
	if token == "" {
		j.mu.Unlock()
		c.account.announceAuthRequired("access token не задан (файл токена пуст или отсутствует)")
		c.log.Errorf("[STREAM %d] [VK Auth] account mode: no VK access token (set -vk-auth-file or FREETURN_VK_TOKEN)", streamID)
		return "", "", nil, ErrVkAuthRequired
	}

	if err := vkDelayRandom(ctx, accountJoinJitterMinMs, accountJoinJitterMaxMs); err != nil {
		j.mu.Unlock()
		return "", "", nil, err
	}

	started := time.Now()
	user, pass, addrs, err := c.accountJoin(ctx, link, token)
	j.mu.Unlock()
	if err != nil {
		if vkAccessTokenInvalid(err) {
			reason := scrubVKTokens(err.Error())
			c.account.announceAuthRequired(reason)
			c.log.Errorf("[STREAM %d] [VK Auth] account mode: VK access token invalid - login required: %s", streamID, reason)
			return "", "", nil, fmt.Errorf("vk account: %w: %s", ErrVkAuthRequired, reason)
		}
		return "", "", nil, err
	}

	j.mu.Lock()
	j.user, j.pass, j.addrs, j.expiresAt = user, pass, addrs, time.Now().Add(accountCredsTTL)
	joined := j.snapshot()
	j.mu.Unlock()
	c.log.Infof("[STREAM %d] [VK Auth] account mode: joined %s… in %v (urls=%d)",
		streamID, link[:min(6, len(link))], time.Since(started).Round(time.Millisecond), len(joined.addrs))
	return user, pass, orderAddrs(addrs, streamID), nil
}

// accountJoin - три API-запроса (см. заголовок файла).
func (c *Client) accountJoin(ctx context.Context, link, token string) (string, string, []string, error) {
	ua := c.currentPersona().UserAgent

	callToken, okBase, err := c.accountGetCallToken(ctx, token, ua)
	if err != nil {
		return "", "", nil, err
	}

	sessionKey, err := c.accountOKLogin(ctx, okBase, accountDeviceID(c.account.seed, link), callToken, ua)
	if err != nil {
		return "", "", nil, fmt.Errorf("anonymLogin: %w", err)
	}

	return c.accountJoinByLink(ctx, okBase, link, sessionKey, ua)
}

func (c *Client) accountGetCallToken(ctx context.Context, token, ua string) (string, string, error) {
	form := url.Values{"access_token": {token}}
	resp, err := c.accountPost(ctx, "https://api.vk.ru/method/messages.getCallToken?v="+APIVersion, form, ua)
	if err != nil {
		return "", "", err
	}
	if e := parseVKAPIError(resp, "getCallToken"); e != nil {
		return "", "", e
	}
	r, ok := resp["response"].(map[string]any)
	if !ok {
		return "", "", errors.New("getCallToken: no response in messages.getCallToken")
	}
	callToken, _ := r["token"].(string)
	if callToken == "" {
		return "", "", errors.New("getCallToken: no token in response")
	}
	apiBase, _ := r["api_base_url"].(string)
	return callToken, accountOKEndpoint(apiBase), nil
}

func (c *Client) accountOKLogin(ctx context.Context, endpoint, deviceID, callToken, ua string) (string, error) {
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
	form := url.Values{
		"session_data":    {string(sessionData)},
		"method":          {"auth.anonymLogin"},
		"format":          {"JSON"},
		"application_key": {okAppKey},
	}
	resp, err := c.accountPost(ctx, endpoint, form, ua)
	if err != nil {
		return "", err
	}
	if e := parseVKAPIError(resp, "anonymLogin"); e != nil {
		return "", e
	}
	sessionKey, _ := resp["session_key"].(string)
	if sessionKey == "" {
		return "", errors.New("anonymLogin: no session_key in response")
	}
	return sessionKey, nil
}

func (c *Client) accountJoinByLink(ctx context.Context, endpoint, link, sessionKey, ua string) (string, string, []string, error) {
	form := url.Values{
		"joinLink":        {link},
		"isVideo":         {"false"},
		"protocolVersion": {"5"},
		"capabilities":    {"2F7F"},
		"method":          {"vchat.joinConversationByLink"},
		"format":          {"JSON"},
		"application_key": {okAppKey},
		"session_key":     {sessionKey},
	}
	resp, err := c.accountPost(ctx, endpoint, form, ua)
	if err != nil {
		return "", "", nil, err
	}
	if e := parseVKAPIError(resp, "join"); e != nil {
		return "", "", nil, e
	}
	return parseTurnServer(resp)
}

func (c *Client) accountPost(ctx context.Context, urlStr string, form url.Values, ua string) (map[string]any, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, urlStr, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("User-Agent", ua)
	req.Header.Set("Origin", "https://vk.ru")
	req.Header.Set("Referer", "https://vk.ru/")
	resp, err := c.account.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer func() { _ = resp.Body.Close() }()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 256*1024))
	if err != nil {
		return nil, fmt.Errorf("read response: %w", err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("HTTP %d: %s", resp.StatusCode, scrubVKTokens(strings.TrimSpace(string(body))))
	}
	var out map[string]any
	if err := json.Unmarshal(body, &out); err != nil {
		return nil, fmt.Errorf("response is not JSON (%d bytes)", len(body))
	}
	return out, nil
}

// parseVKAPIError - разобранный error-объект VK/OK API; nil, если ошибки нет.
// OK любит возвращать присланный session_data в тексте ошибки - токены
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

func asVKAPIError(err error) *vkAPIError {
	var e *vkAPIError
	if errors.As(err, &e) {
		return e
	}
	return nil
}

// vkAccessTokenInvalid - невалидный access_token (код 5 или текст про
// access token). Rate limit и ошибки самого звонка - не повод просить
// повторный вход.
func vkAccessTokenInvalid(err error) bool {
	if e := asVKAPIError(err); e != nil {
		return e.Code == 5 || strings.Contains(strings.ToLower(e.Msg), "access token")
	}
	if err == nil {
		return false
	}
	text := strings.ToLower(err.Error())
	return strings.Contains(text, "access token")
}

// accountOKEndpoint - хост OK из ответа VK используем только если это
// https-хост звонков okcdn.ru/ok.ru, иначе дефолтный.
func accountOKEndpoint(apiBase string) string {
	u, err := url.Parse(apiBase)
	if err == nil && u.Scheme == "https" {
		host := u.Hostname()
		if strings.HasSuffix(host, ".okcdn.ru") || strings.HasSuffix(host, ".ok.ru") || host == "ok.ru" {
			return strings.TrimRight(apiBase, "/") + "/fb.do"
		}
	}
	return defaultOKBase + "/fb.do"
}

// accountDeviceID - постоянный device_id на пару «устройство + ссылка»:
// при обновлении кредов VK видит то же устройство, а не новое каждые 9 минут.
func accountDeviceID(seed, link string) string {
	h := sha1.Sum([]byte("freeturn:" + seed + ":" + link))
	return uuid.NewSHA1(uuid.NameSpaceOID, h[:]).String()
}

// scrubVKTokens вырезает длинные токены из текстов ошибок: строки уходят
// в лог приложения и видны пользователю.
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
