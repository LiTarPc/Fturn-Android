package vkauth

import (
	"context"
	"errors"
	"io"
	"os"
	"strings"
	"sync/atomic"
	"testing"

	tlsclient "github.com/bogdanfinn/tls-client"
)

func TestIsVkAnonDisabledError(t *testing.T) {
	cases := []struct {
		err  error
		want bool
	}{
		{nil, false},
		// Реальные ответы VK от 02.12.2026.
		{errors.New("getCallToken: error_code=960 Call requires auth: anonymous calls are disabled"), true},
		{&vkAPIError{Source: "anonymLogin", Code: 9005, Msg: "Call requires auth: anonymous calls are disabled"}, true},
		{errors.New("error_code=960"), true},
		{errors.New("error_code=9600 something"), false},
		{errors.New("HTTP 200: {\"error\":{\"error_code\":9005,\"error_msg\":\"Call requires auth: anonymous calls are disabled\"}}"), true},
		{&vkAPIError{Source: "join", Code: 9000, Msg: "Call not found"}, false},
		{&vkAPIError{Source: "join", Code: 951, Msg: "call not found"}, false},
		{errors.New("captcha_required"), false},
		{errors.New("anonymous call token expired"), false},
	}
	for _, c := range cases {
		if got := IsVkAnonDisabledError(c.err); got != c.want {
			t.Errorf("IsVkAnonDisabledError(%v) = %v, want %v", c.err, got, c.want)
		}
	}
}

func TestVkAnonDisabledFromAPIError(t *testing.T) {
	cases := []struct {
		obj  map[string]any
		want bool
	}{
		{map[string]any{"error_code": float64(960), "error_msg": "Call requires auth: anonymous calls are disabled"}, true},
		{map[string]any{"error_code": float64(9005), "error_msg": "Call requires auth"}, true},
		{map[string]any{"error_code": float64(9000), "error_msg": "Call not found"}, false},
		{map[string]any{"error_code": float64(5), "error_msg": "access token is not valid"}, false},
		{map[string]any{}, false},
	}
	for _, c := range cases {
		if got := vkAnonDisabledFromAPIError(c.obj); got != c.want {
			t.Errorf("vkAnonDisabledFromAPIError(%v) = %v, want %v", c.obj, got, c.want)
		}
	}
}

func TestVkAccessTokenInvalid(t *testing.T) {
	cases := []struct {
		err  error
		want bool
	}{
		{nil, false},
		{&vkAPIError{Source: "getCallToken", Code: 5, Msg: "Invalid access token"}, true},
		{&vkAPIError{Source: "getCallToken", Code: 6, Msg: "Too many requests"}, false},
		{&vkAPIError{Source: "join", Code: 9000, Msg: "Call not found"}, false},
		{&vkAPIError{Source: "anonymLogin", Code: 0, Msg: "Access token has expired"}, true},
		{errors.New("getCallToken: no response in messages.getCallToken"), false},
	}
	for _, c := range cases {
		if got := vkAccessTokenInvalid(c.err); got != c.want {
			t.Errorf("vkAccessTokenInvalid(%v) = %v, want %v", c.err, got, c.want)
		}
	}
}

func TestVkAPIError(t *testing.T) {
	if e := parseVKAPIError(map[string]any{"response": map[string]any{"token": "t"}}, "getCallToken"); e != nil {
		t.Errorf("parseVKAPIError(success) = %v, want nil", e)
	}
	e := parseVKAPIError(map[string]any{"error": map[string]any{
		"error_code": float64(5),
		"error_msg":  "Invalid access token",
	}}, "getCallToken")
	if e == nil || e.Code != 5 || e.Msg != "Invalid access token" || e.Source != "getCallToken" {
		t.Fatalf("vkAPIError = %+v", e)
	}
	// Плоский error_code (OK fb.do) тоже разбирается.
	e = parseVKAPIError(map[string]any{"error_code": float64(9000), "error_msg": "Call not found"}, "join")
	if e == nil || e.Code != 9000 {
		t.Fatalf("parseVKAPIError(flat) = %+v", e)
	}
	if got := e.Error(); got == "" {
		t.Error("vkAPIError.Error() is empty")
	}
	if got := parseVKAPIError(map[string]any{"session_key": "k"}, "anonymLogin"); got != nil {
		t.Errorf("parseVKAPIError(no error) = %v, want nil", got)
	}
}

func TestScrubVKTokens(t *testing.T) {
	long := "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8" // 36 символов
	in := "session_data=" + long + " failed"
	out := scrubVKTokens(in)
	if out == in {
		t.Fatal("scrubVKTokens did not replace the long token")
	}
	if got := scrubVKTokens("short error text"); got != "short error text" {
		t.Errorf("scrubVKTokens changed a clean text: %q", got)
	}
	// Токен из query-строки ошибки тоже вырезается.
	if got := scrubVKTokens("access_token=" + long); got == "access_token="+long {
		t.Error("scrubVKTokens left the token in the query string")
	}
}

func TestAccountOKEndpoint(t *testing.T) {
	cases := []struct {
		in, want string
	}{
		{"https://calls.okcdn.ru/", "https://calls.okcdn.ru/fb.do"},
		{"https://calls.okcdn.ru", "https://calls.okcdn.ru/fb.do"},
		{"https://video-calls.ok.ru/", "https://video-calls.ok.ru/fb.do"},
		{"http://calls.okcdn.ru/", defaultOKBase + "/fb.do"}, // не https
		{"https://evil.example.com/", defaultOKBase + "/fb.do"},
		{"https://okcdn.ru.evil.example/", defaultOKBase + "/fb.do"},
		{"", defaultOKBase + "/fb.do"},
		{"not a url", defaultOKBase + "/fb.do"},
	}
	for _, c := range cases {
		if got := accountOKEndpoint(c.in); got != c.want {
			t.Errorf("accountOKEndpoint(%q) = %q, want %q", c.in, got, c.want)
		}
	}
}

func TestAccountDeviceIDStable(t *testing.T) {
	a := accountDeviceID("seed", "link1")
	b := accountDeviceID("seed", "link1")
	c := accountDeviceID("seed", "link2")
	if a != b {
		t.Error("accountDeviceID is not stable for the same (seed, link)")
	}
	if a == c {
		t.Error("accountDeviceID collides across different links")
	}
}

func TestParseTurnServer(t *testing.T) {
	// Формат адресов, который режет парсер (как в проде): turn:ip:port?query.
	user, pass, addrs, err := parseTurnServer(map[string]any{
		"turn_server": map[string]any{
			"username":   "u1",
			"credential": "p1",
			"urls":       []any{"turn:1.2.3.4:443?transport=udp", "turns:5.6.7.8:443?x=1"},
		},
	})
	if err != nil || user != "u1" || pass != "p1" || len(addrs) != 2 || addrs[0] != "1.2.3.4:443" || addrs[1] != "5.6.7.8:443" {
		t.Fatalf("parseTurnServer = (%q, %q, %v, %v)", user, pass, addrs, err)
	}

	if _, _, _, err = parseTurnServer(map[string]any{"error_msg": "error.webrtc.auth.anonym_token.outdated"}); !errors.Is(err, ErrAnonymTokenOutdated) {
		t.Errorf("outdated token error = %v, want ErrAnonymTokenOutdated", err)
	}
	if _, _, _, err = parseTurnServer(map[string]any{}); err == nil {
		t.Error("parseTurnServer(missing) should fail")
	}
	if _, _, _, err = parseTurnServer(map[string]any{"turn_server": map[string]any{"username": "u", "credential": "p"}}); err == nil {
		t.Error("parseTurnServer(no urls) should fail")
	}
}

func TestIsAuthErrorVkAuthRequired(t *testing.T) {
	if !IsAuthError(ErrVkAuthRequired) {
		t.Error("ErrVkAuthRequired must be a retryable auth error")
	}
	if !IsAuthError(errors.Join(ErrVkAuthRequired, errors.New("vk account: VK_AUTH_REQUIRED: getCallToken: error_code=5 invalid"))) {
		t.Error("wrapped ErrVkAuthRequired must be a retryable auth error")
	}
	if IsAuthError(ErrVkAnonDisabled) {
		t.Error("ErrVkAnonDisabled must not be retried (terminal)")
	}
}

// Без этого теста фикс 02.12.2026 рыхлый: ErrVkAnonDisabled не входит в
// терминальный список fetch() (свои маркеры в chain), и маркер
// VK_ANON_DISABLED| уходил бы в stdout только через мёртвую ветку —
// приложение никогда бы не показало окно входа.
func TestFetchAnnouncesVkAnonDisabledOnce(t *testing.T) {
	// t.Parallel() нельзя: перехват stdout глобальный, а vkAnonDisabledOnce
	// живёт на пакетном уровне — этот тест его единственный потребитель.
	oldStdout := os.Stdout
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatalf("os.Pipe: %v", err)
	}
	os.Stdout = w
	defer func() { os.Stdout = oldStdout }()

	var calls int32
	c := newTestClient(t, func(context.Context, string, int, VKCredentials, tlsclient.CookieJar) (string, string, []string, error) {
		atomic.AddInt32(&calls, 1)
		return "", "", nil, ErrVkAnonDisabled
	})

	// Два последовательных fetch'а: каждый должен сразу отвалиться с
	// ErrVkAnonDisabled, не проходя остальные client_id.
	for i := 1; i <= 2; i++ {
		if _, _, _, err := c.fetch(context.Background(), "link", i); !errors.Is(err, ErrVkAnonDisabled) {
			t.Fatalf("fetch(%d) = %v, want ErrVkAnonDisabled", i, err)
		}
	}

	w.Close()
	out, err := io.ReadAll(r)
	if err != nil {
		t.Fatalf("reading captured stdout: %v", err)
	}
	if got := strings.Count(string(out), "VK_ANON_DISABLED|"); got != 1 {
		t.Errorf("VK_ANON_DISABLED| marker emitted %d times, want exactly 1 (sync.Once)", got)
	}
	if got := atomic.LoadInt32(&calls); got != 2 {
		t.Errorf("tokenChain called %d times, want 2 (one per fetch, no burning the rest of the credentials)", got)
	}
}
