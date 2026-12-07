package main

import (
	"context"
	"errors"
	"net"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/samosvalishe/free-turn-proxy/internal/captcha"
	"github.com/samosvalishe/free-turn-proxy/internal/captcha/browserprofile"
	"github.com/samosvalishe/free-turn-proxy/internal/captcha/manual"
	"github.com/samosvalishe/free-turn-proxy/internal/captcha/personanet"
	"github.com/samosvalishe/free-turn-proxy/internal/captchaipc"
	"github.com/samosvalishe/free-turn-proxy/internal/captchasolver"
	"github.com/samosvalishe/free-turn-proxy/internal/config"
	"github.com/samosvalishe/free-turn-proxy/internal/logx"
)

var workspaceCaptchaLogOnce sync.Once

// workspaceCaptchaHost connects the Android captcha IPC host (FTURN_EVENT +
// authenticated local HTTP, see internal/captchaipc/PROTOCOL.md) to the
// WorkSpace provider. Without the IPC environment the CLI keeps the upstream
// behavior: no automatic solver is installed and a captcha challenge fails
// with an explicit error instead of silently hanging.
func workspaceCaptchaHost(ctx context.Context, cfg *config.Client, logger logx.Logger) (func(net.Dialer) captchasolver.Solver, func()) {
	broker, err := captchaipc.FromEnvironment(ctx)
	if err != nil {
		logger.Warnf("[Captcha] IPC host unavailable: %v", err)
		return nil, func() {}
	}
	if broker == nil {
		return nil, func() {}
	}
	workspaceCaptchaLogOnce.Do(func() {
		captcha.SetLogger(logger)
		manual.SetLogger(logger)
	})
	profile := browserprofile.For(browserprofile.PlatformFromString(string(cfg.VK.Platform)), browserprofile.Identity{Seed: cfg.ClientID})
	solver := func(dialer net.Dialer) captchasolver.Solver {
		return func(ctx context.Context, fields map[string]any) (string, error) {
			challenge := captcha.ParseError(fields)
			if challenge == nil || !challenge.IsCaptcha() {
				return "", errors.New("CAPTCHA challenge is incomplete")
			}
			u, err := url.Parse(challenge.RedirectURI)
			if err != nil || u.Scheme != "https" || u.User != nil || !workspaceCaptchaAllowedHost(u.Hostname()) {
				return "", errors.New("CAPTCHA redirect is outside the VK service")
			}
			if err := broker.Acquire(ctx); err != nil {
				return "", err
			}
			defer broker.Release()

			solveCtx, cancel := context.WithTimeout(ctx, 3*time.Minute)
			defer cancel()
			var id string
			var presentErr error
			captureCtx, captureCancel := context.WithTimeout(solveCtx, 30*time.Second)
			pow, err := manual.CapturePowViaProxyWithPresenter(captureCtx, challenge.RedirectURI, dialer, profile, func(raw string) {
				id, presentErr = broker.Begin(solveCtx, raw, "browser")
				if presentErr != nil {
					cancel()
				}
			})
			captureCancel()
			token := ""
			if err == nil {
				client, cerr := personanet.NewClient(profile, dialer, personanet.NewCookieJar())
				if cerr != nil {
					err = cerr
				} else {
					token, err = captcha.SolveWithBrowserPow(solveCtx, challenge, 1, client, profile, logger, pow)
					client.CloseIdleConnections()
				}
			}
			if id != "" {
				phase := "resolved"
				if err != nil || token == "" {
					phase = "unavailable"
				}
				if errors.Is(solveCtx.Err(), context.DeadlineExceeded) {
					phase = "expired"
				} else if solveCtx.Err() != nil {
					phase = "cancelled"
				}
				broker.End(id, phase)
			}
			if presentErr != nil {
				return "", presentErr
			}
			return token, err
		}
	}
	return solver, func() { broker.Close() }
}

func workspaceCaptchaAllowedHost(host string) bool {
	for _, suffix := range []string{"vk.com", "vk.ru", "ok.ru", "okcdn.ru", "myteam.mail.ru", "vmailru.net"} {
		if host == suffix || strings.HasSuffix(host, "."+suffix) {
			return true
		}
	}
	return false
}
