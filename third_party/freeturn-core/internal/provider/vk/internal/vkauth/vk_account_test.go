package vkauth

import (
	"context"
	"errors"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	fhttp "github.com/bogdanfinn/fhttp"

	"github.com/LiTarPc/fturn-core/internal/logx"
)

// fakeDoer — фейк HTTP-клиента с браузерным отпечатком: маршрутизирует
// запросы по host, запоминает Cookie/User-Agent (чтобы проверить, что
// куки сессии уходят только на login.vk.ru, а не на api.vk.ru/okcdn.ru).
type fakeDoer struct {
	mu      sync.Mutex
	hostFn  map[string]func(req *fhttp.Request) *fhttp.Response
	hosts   []string
	cookies map[string]string
	ua      map[string]string
}

func (f *fakeDoer) Do(req *fhttp.Request) (*fhttp.Response, error) {
	host := req.URL.Host
	f.mu.Lock()
	f.hosts = append(f.hosts, host)
	f.cookies[host] = req.Header.Get("Cookie")
	f.ua[host] = req.Header.Get("User-Agent")
	fn := f.hostFn[host]
	f.mu.Unlock()
	if fn == nil {
		return nil, errors.New("fakeDoer: no handler for " + host)
	}
	resp := fn(req)
	if resp.Body == nil {
		resp.Body = io.NopCloser(strings.NewReader(""))
	}
	return resp, nil
}

func (f *fakeDoer) CloseIdleConnections() {}

func (f *fakeDoer) requestCount(host string) int {
	f.mu.Lock()
	defer f.mu.Unlock()
	n := 0
	for _, h := range f.hosts {
		if h == host {
			n++
		}
	}
	return n
}

func jsonResp(status int, body string, setCookie ...string) *fhttp.Response {
	h := fhttp.Header{}
	for _, c := range setCookie {
		h.Add("Set-Cookie", c)
	}
	return &fhttp.Response{
		StatusCode: status,
		Header:     h,
		Body:       io.NopCloser(strings.NewReader(body)),
	}
}

func writeSession(t *testing.T, file, json string) {
	t.Helper()
	if err := os.WriteFile(file, []byte(json), 0o600); err != nil {
		t.Fatal(err)
	}
}

func readSession(t *testing.T, file string) string {
	t.Helper()
	b, err := os.ReadFile(file)
	if err != nil {
		t.Fatalf("read session file: %v", err)
	}
	return string(b)
}

// newTestAccountClient собирает Client в account-режиме с фейковым HTTP.
func newTestAccountClient(t *testing.T, file string, doer *fakeDoer) *Client {
	t.Helper()
	c := New(Config{
		AuthMode:        AuthModeAccount,
		AuthFile:        file,
		FingerprintSeed: "test-seed",
		Log:             logx.Nop(),
	})
	if c.account == nil {
		t.Fatal("account mode not initialized")
	}
	c.account.newClient = func() (httpDoer, error) { return doer, nil }
	c.minFetchIntervalFn = func() time.Duration { return 0 }
	return c
}

// dropCaches сбрасывает и join-кеш ссылки, и кэш кредов потока, чтобы
// следующий вход шёл в полную цепочку (в проде креды живут 9 минут).
func dropCaches(c *Client, link string, streamID int) {
	j := c.account.joinFor(link)
	j.mu.Lock()
	j.expiresAt = time.Time{}
	j.addrs = nil
	j.mu.Unlock()
	c.store.Get(streamID).Invalidate()
}

const testLink = "https://vk.ru/call/join/test123"

// Формат адресов как в проде (см. TestParseTurnServer): turn:ip:port?query.
const turnServerOK = `{"turn_server":{"username":"user1","credential":"pass1","urls":["turn:192.0.2.1:3478?transport=udp","turn:192.0.2.2:3478?transport=udp"]}}`

// okHandler разбирает POST-форму okcdn и отдаёт нужные ответы по method.
func okHandler(loginBody, join1, join2 string, joins *int) func(*fhttp.Request) *fhttp.Response {
	return func(req *fhttp.Request) *fhttp.Response {
		body, _ := io.ReadAll(req.Body)
		form, _ := url.ParseQuery(string(body))
		switch form.Get("method") {
		case "auth.anonymLogin":
			return jsonResp(200, loginBody)
		case "vchat.joinConversationByLink":
			*joins++
			if *joins == 1 && join1 != "" {
				return jsonResp(200, join1)
			}
			if *joins > 1 && join2 != "" {
				return jsonResp(200, join2)
			}
			if join2 == "" {
				return jsonResp(200, join1)
			}
			return jsonResp(200, turnServerOK)
		}
		return jsonResp(400, `{"error_msg":"unknown method"}`)
	}
}

func TestAccountModeWebSessionChain(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "vk-session.json")
	writeSession(t, file, `{"cookies":"remixsid=orig; pt1=abc","ua":"TestUA/1.0"}`)

	var joins int
	doer := &fakeDoer{
		hostFn: map[string]func(*fhttp.Request) *fhttp.Response{
			"login.vk.ru": func(*fhttp.Request) *fhttp.Response {
				return jsonResp(200,
					`{"type":"okay","data":{"access_token":"web-1"}}`,
					"remixsid=rotated; Path=/; Domain=.vk.ru",
					"new_cookie=x; Path=/",
				)
			},
			"api.vk.ru": func(*fhttp.Request) *fhttp.Response {
				return jsonResp(200, `{"response":{"token":"call-1"}}`)
			},
			"calls.okcdn.ru": okHandler(`{"session_key":"ok-1"}`, turnServerOK, "", &joins),
		},
		cookies: map[string]string{},
		ua:      map[string]string{},
	}
	c := newTestAccountClient(t, file, doer)

	user, pass, addrs, err := c.GetCredentials(context.Background(), testLink, 1)
	if err != nil {
		t.Fatalf("GetCredentials: %v", err)
	}
	if user != "user1" || pass != "pass1" {
		t.Errorf("creds = (%q, %q), want (user1, pass1)", user, pass)
	}
	if len(addrs) != 2 || addrs[0] != "192.0.2.1:3478" {
		t.Errorf("addrs = %v", addrs)
	}
	if joins != 1 {
		t.Errorf("joins = %d, want 1", joins)
	}

	// Куки сессии ушли только на login.vk.ru.
	doer.mu.Lock()
	loginCookie := doer.cookies["login.vk.ru"]
	apiCookie := doer.cookies["api.vk.ru"]
	okCookie := doer.cookies["calls.okcdn.ru"]
	doer.mu.Unlock()
	if !strings.Contains(loginCookie, "remixsid=orig") {
		t.Errorf("login.vk.ru Cookie = %q, want remixsid=orig", loginCookie)
	}
	if apiCookie != "" || okCookie != "" {
		t.Errorf("Cookie leaked: api.vk.ru=%q okcdn=%q", apiCookie, okCookie)
	}

	// UA сессии важнее UA персоны — на всех хостах.
	for host, got := range doer.ua {
		if got != "TestUA/1.0" {
			t.Errorf("%s UA = %q, want TestUA/1.0", host, got)
		}
	}

	// Ротация Set-Cookie из login.vk.ru слита в файл (иначе remixsid
	// протухнет через минуту), UA сохранён.
	got := readSession(t, file)
	for _, want := range []string{`"cookies":"remixsid=rotated; pt1=abc; new_cookie=x"`, `"ua":"TestUA/1.0"`} {
		if !strings.Contains(got, want) {
			t.Errorf("session file = %s, want %s", got, want)
		}
	}
}

func TestAccountModeSessionExpired(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "vk-session.json")
	writeSession(t, file, `{"cookies":"remixsid=dead"}`)

	doer := &fakeDoer{
		hostFn: map[string]func(*fhttp.Request) *fhttp.Response{
			"login.vk.ru": func(*fhttp.Request) *fhttp.Response {
				return jsonResp(200, `{"type":"expired","error_info":"invalid session"}`)
			},
		},
		cookies: map[string]string{},
		ua:      map[string]string{},
	}
	c := newTestAccountClient(t, file, doer)

	_, _, _, err := c.GetCredentials(context.Background(), testLink, 1)
	if !errors.Is(err, ErrVkAuthRequired) {
		t.Fatalf("err = %v, want ErrVkAuthRequired", err)
	}
	// Ядро удалило файл: приложение получит VK_AUTH_REQUIRED и предложит
	// повторный вход.
	if _, err := os.Stat(file); !os.IsNotExist(err) {
		t.Errorf("session file still exists after expiry (stat err=%v)", err)
	}
}

func TestAccountModeNoSessionFile(t *testing.T) {
	doer := &fakeDoer{
		hostFn:  map[string]func(*fhttp.Request) *fhttp.Response{},
		cookies: map[string]string{},
		ua:      map[string]string{},
	}
	c := newTestAccountClient(t, filepath.Join(t.TempDir(), "missing.json"), doer)

	_, _, _, err := c.GetCredentials(context.Background(), testLink, 1)
	if !errors.Is(err, ErrVkAuthRequired) {
		t.Fatalf("err = %v, want ErrVkAuthRequired", err)
	}
	doer.mu.Lock()
	n := len(doer.hosts)
	doer.mu.Unlock()
	if n != 0 {
		t.Errorf("VK requests = %d, want 0 (файла нет - не бьёмся в VK)", n)
	}
}

func TestAccountModeRateLimitBackoff(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "vk-session.json")
	writeSession(t, file, `{"cookies":"a=1"}`)

	doer := &fakeDoer{
		hostFn: map[string]func(*fhttp.Request) *fhttp.Response{
			"login.vk.ru": func(*fhttp.Request) *fhttp.Response {
				return jsonResp(429, "")
			},
		},
		cookies: map[string]string{},
		ua:      map[string]string{},
	}
	c := newTestAccountClient(t, file, doer)

	_, _, _, err := c.GetCredentials(context.Background(), testLink, 1)
	if !errors.Is(err, ErrVKRateLimit) {
		t.Fatalf("err = %v, want ErrVKRateLimit", err)
	}
	first := doer.requestCount("login.vk.ru")
	if first != 1 {
		t.Fatalf("login.vk.ru requests = %d, want 1", first)
	}

	// В backoff повторный вход без сети.
	dropCaches(c, testLink, 2)
	_, _, _, err = c.GetCredentials(context.Background(), testLink, 2)
	if !errors.Is(err, ErrVKRateLimit) {
		t.Fatalf("second err = %v, want ErrVKRateLimit (backoff)", err)
	}
	if got := doer.requestCount("login.vk.ru"); got != first {
		t.Errorf("login.vk.ru requests during backoff = %d, want %d (без сети)", got, first)
	}
}

func TestAccountModeWebTokenStaleCascade(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "vk-session.json")
	writeSession(t, file, `{"cookies":"a=1"}`)

	var mints, execs, joins int
	doer := &fakeDoer{
		hostFn: map[string]func(*fhttp.Request) *fhttp.Response{
			"login.vk.ru": func(*fhttp.Request) *fhttp.Response {
				mints++
				return jsonResp(200, `{"type":"okay","data":{"access_token":"web-`+itoa(mints)+`"}}`)
			},
			"api.vk.ru": func(req *fhttp.Request) *fhttp.Response {
				execs++
				body, _ := io.ReadAll(req.Body)
				if strings.Contains(string(body), "web-1") {
					return jsonResp(200, `{"error":{"error_code":5,"error_msg":"invalid token"}}`)
				}
				return jsonResp(200, `{"response":{"token":"call-1"}}`)
			},
			"calls.okcdn.ru": okHandler(`{"session_key":"ok-1"}`, turnServerOK, "", &joins),
		},
		cookies: map[string]string{},
		ua:      map[string]string{},
	}
	c := newTestAccountClient(t, file, doer)

	user, _, _, err := c.GetCredentials(context.Background(), testLink, 1)
	if err != nil {
		t.Fatalf("GetCredentials: %v", err)
	}
	if user != "user1" {
		t.Errorf("user = %q, want user1", user)
	}
	if mints != 2 || execs != 2 || joins != 1 {
		t.Errorf("mints=%d execs=%d joins=%d, want 2/2/1 (каскад: web-1 протух, web-2 прошёл)", mints, execs, joins)
	}
}

func TestAccountModeOKSessionStaleCascade(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "vk-session.json")
	writeSession(t, file, `{"cookies":"a=1"}`)

	var joins int
	doer := &fakeDoer{
		hostFn: map[string]func(*fhttp.Request) *fhttp.Response{
			"login.vk.ru": func(*fhttp.Request) *fhttp.Response {
				return jsonResp(200, `{"type":"okay","data":{"access_token":"web-1"}}`)
			},
			"api.vk.ru":      func(*fhttp.Request) *fhttp.Response { return jsonResp(200, `{"response":{"token":"call-1"}}`) },
			"calls.okcdn.ru": okHandler(`{"session_key":"ok-2"}`, `{"error":{"error_code":102,"error_msg":"session invalid"}}`, turnServerOK, &joins),
		},
		cookies: map[string]string{},
		ua:      map[string]string{},
	}
	c := newTestAccountClient(t, file, doer)

	user, _, _, err := c.GetCredentials(context.Background(), testLink, 1)
	if err != nil {
		t.Fatalf("GetCredentials: %v", err)
	}
	if user != "user1" {
		t.Errorf("user = %q, want user1", user)
	}
	if joins != 2 {
		t.Errorf("joins = %d, want 2 (первый 102 -> OK-сессия обновлена -> второй прошёл)", joins)
	}
}

// RejectedHash: VK отклонил сессию — файл удалён, но приложение (или
// «тихий» refresh) может перезаписать те же протухшие куки. Ядро не должно
// зациклиться: те же куки = отсутствующая сессия, без запросов к VK.
func TestAccountModeRejectedSessionLoopGuard(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "vk-session.json")
	stale := `{"cookies":"remixsid=stale"}`
	writeSession(t, file, stale)

	doer := &fakeDoer{
		hostFn: map[string]func(*fhttp.Request) *fhttp.Response{
			"login.vk.ru": func(*fhttp.Request) *fhttp.Response {
				return jsonResp(200, `{"type":"expired","error_info":"invalid session"}`)
			},
		},
		cookies: map[string]string{},
		ua:      map[string]string{},
	}
	c := newTestAccountClient(t, file, doer)

	if _, _, _, err := c.GetCredentials(context.Background(), testLink, 1); !errors.Is(err, ErrVkAuthRequired) {
		t.Fatalf("first err = %v, want ErrVkAuthRequired", err)
	}
	if got := doer.requestCount("login.vk.ru"); got != 1 {
		t.Fatalf("login.vk.ru requests = %d, want 1", got)
	}

	// Приложение перезаписывает те же куки (WebView ещё хранит старые).
	writeSession(t, file, stale)
	dropCaches(c, testLink, 2)
	if _, _, _, err := c.GetCredentials(context.Background(), testLink, 2); !errors.Is(err, ErrVkAuthRequired) {
		t.Fatalf("second err = %v, want ErrVkAuthRequired", err)
	}
	if got := doer.requestCount("login.vk.ru"); got != 1 {
		t.Errorf("login.vk.ru requests = %d, want 1 (те же куки не бьёмся в VK)", got)
	}
}

// Смена сессии (повторный вход) сбрасывает производные токены: цепочка
// митится заново уже по новым кукам.
func TestAccountModeSessionChangeResetsTokens(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "vk-session.json")
	writeSession(t, file, `{"cookies":"remixsid=first"}`)

	var mints, joins int
	doer := &fakeDoer{
		hostFn: map[string]func(*fhttp.Request) *fhttp.Response{
			"login.vk.ru": func(*fhttp.Request) *fhttp.Response {
				mints++
				return jsonResp(200, `{"type":"okay","data":{"access_token":"web-`+itoa(mints)+`"}}`)
			},
			"api.vk.ru":      func(*fhttp.Request) *fhttp.Response { return jsonResp(200, `{"response":{"token":"call-1"}}`) },
			"calls.okcdn.ru": okHandler(`{"session_key":"ok-1"}`, turnServerOK, "", &joins),
		},
		cookies: map[string]string{},
		ua:      map[string]string{},
	}
	c := newTestAccountClient(t, file, doer)

	if _, _, _, err := c.GetCredentials(context.Background(), testLink, 1); err != nil {
		t.Fatalf("first join: %v", err)
	}
	if mints != 1 {
		t.Fatalf("mints = %d, want 1", mints)
	}

	// Пользователь перелогинился: файл с новыми куками.
	writeSession(t, file, `{"cookies":"remixsid=second"}`)
	dropCaches(c, testLink, 2)
	if _, _, _, err := c.GetCredentials(context.Background(), testLink, 2); err != nil {
		t.Fatalf("second join: %v", err)
	}
	if mints != 2 {
		t.Errorf("mints = %d, want 2 (токены по старым кукам сброшены)", mints)
	}
	doer.mu.Lock()
	cookie := doer.cookies["login.vk.ru"]
	doer.mu.Unlock()
	if !strings.Contains(cookie, "remixsid=second") {
		t.Errorf("login.vk.ru Cookie = %q, want remixsid=second", cookie)
	}
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b [20]byte
	i := len(b)
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	return string(b[i:])
}

// --- куки сессии: store, парсинг, файл ---

func TestCookieStoreMergeRotation(t *testing.T) {
	s := newCookieStore("a=1; b=2; c=3")
	now := time.Now()
	changed := s.merge([]*fhttp.Cookie{
		{Name: "b", Value: "9"},
		{Name: "c", Value: "", MaxAge: -1}, // истёкла — удалить
		{Name: "d", Value: "new"},
	}, now)
	if !changed {
		t.Fatal("merge: changed = false, want true")
	}
	if got := s.header(); got != "a=1; b=9; d=new" {
		t.Errorf("header = %q, want %q", got, "a=1; b=9; d=new")
	}

	// Повторное слияние тех же кук — изменений нет.
	if s.merge([]*fhttp.Cookie{{Name: "b", Value: "9"}, {Name: "d", Value: "new"}}, now) {
		t.Error("merge identical: changed = true, want false")
	}

	// DELETED — тоже удаление.
	if !s.merge([]*fhttp.Cookie{{Name: "d", Value: "DELETED"}}, now) {
		t.Error("merge DELETED: changed = false, want true")
	}
	if got := s.header(); got != "a=1; b=9" {
		t.Errorf("header after DELETED = %q, want %q", got, "a=1; b=9")
	}
}

func TestCookieStoreFilterHost(t *testing.T) {
	cookies := []*fhttp.Cookie{
		{Name: "a", Value: "1"},
		{Name: "b", Value: "2", Domain: ".vk.ru"},
		{Name: "c", Value: "3", Domain: ".other.com"},
	}
	got := filterCookiesForHost(cookies, "login.vk.ru")
	if len(got) != 2 || got[0].Name != "a" || got[1].Name != "b" {
		t.Errorf("filter = %+v, want a + b (.vk.ru)", got)
	}
}

func TestParseSessionInput(t *testing.T) {
	s, err := ParseSessionInput(`{"cookies":"b=2; a=1 ","ua":"UA/1"}`)
	if err != nil {
		t.Fatalf("JSON: %v", err)
	}
	if s.Cookies != "b=2; a=1" || s.UserAgent != "UA/1" {
		t.Errorf("parsed = %+v", s)
	}

	s2, err := ParseSessionInput("  a=1; b=2  ")
	if err != nil {
		t.Fatalf("raw: %v", err)
	}
	if s2.Cookies != "a=1; b=2" {
		t.Errorf("raw cookies = %q", s2.Cookies)
	}

	for name, in := range map[string]string{
		"empty":    "",
		"no-pairs": `{"cookies":"   "}`,
		"bad-json": `{"cookies":`,
	} {
		if s, err := ParseSessionInput(in); err == nil || s.Cookies != "" {
			t.Errorf("%s: err=%v s=%+v, want error/empty", name, err, s)
		}
	}

	// UA с CRLF не фатален: чистим в пустую (цепочка возьмёт UA персоны).
	if s, err := ParseSessionInput(`{"cookies":"a=1","ua":"bad\rUA"}`); err != nil || s.Cookies != "a=1" || s.UserAgent != "" {
		t.Errorf("ua-with-crlf: err=%v s=%+v, want success with empty UA", err, s)
	}
}

func TestSaveSessionFile(t *testing.T) {
	file := filepath.Join(t.TempDir(), "vk-session.json")
	if !saveSessionFile(file, VKSessionData{Cookies: "a=1", UserAgent: "ua"}) {
		t.Fatal("save: false, want true")
	}
	got := readSession(t, file)
	if !strings.Contains(got, `"cookies":"a=1"`) || !strings.Contains(got, `"ua":"ua"`) {
		t.Errorf("file = %s", got)
	}
	if runtime.GOOS != "windows" {
		st, err := os.Stat(file)
		if err != nil {
			t.Fatal(err)
		}
		if perm := st.Mode().Perm(); perm&0o600 != 0o600 || perm&0o177 != 0 {
			t.Errorf("mode = %o, want 0600 (в файле куки сессии)", perm)
		}
	}
	if saveSessionFile(file, VKSessionData{}) {
		t.Error("save empty: true, want false")
	}
}
