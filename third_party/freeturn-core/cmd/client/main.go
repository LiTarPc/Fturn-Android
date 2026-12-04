package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/LiTarPc/fturn-core/internal/clientid"
	"github.com/LiTarPc/fturn-core/internal/config"
	"github.com/LiTarPc/fturn-core/internal/logx"
	"github.com/LiTarPc/fturn-core/internal/provider/vk"
	"github.com/LiTarPc/fturn-core/internal/proxy/udprelay"
	"github.com/LiTarPc/fturn-core/internal/session"
	"github.com/LiTarPc/fturn-core/internal/sub"
	"github.com/LiTarPc/fturn-core/internal/wire/rtpopus"
)

// version is populated at build time via -ldflags "-X main.version=...".
var version = "dev"

func main() {
	args := os.Args[1:]
	for _, arg := range args {
		if arg == "-version" || arg == "--version" {
			v := version
			if v != "dev" && !strings.HasPrefix(v, "v") {
				v = "v" + v
			}
			fmt.Println(v)
			return
		}
	}

	// Резолв подписки до парсинга даёт обязательный peer для валидации.
	if subURL := config.PeekSubURL(args); subURL != "" {
		s, ferr := sub.Fetch(context.Background(), subURL)
		if ferr != nil {
			log.Fatalf("failed to fetch subscription: %v", ferr)
		}
		if len(s.Nodes) == 0 || s.Nodes[0].URI == nil {
			log.Fatalf("no nodes found in subscription")
		}
		args = append(args, s.Nodes[0].URI.String())
	}

	cfg, err := config.ParseClient(args, os.Stderr)
	if err != nil {
		if errors.Is(err, flag.ErrHelp) {
			os.Exit(0)
		}
		log.Fatalf("%v", err)
	}

	if cfg.Obf.GenKey {
		key, gerr := rtpopus.GenKeyHex()
		if gerr != nil {
			log.Fatalf("gen-obf-key: %v", gerr)
		}
		fmt.Println(key)
		return
	}

	logger := logx.New(cfg.Log.Debug)
	logger.Infof("Ftcore client version=%s", version)

	idPaths := clientid.DefaultPaths()
	id, persisted, err := clientid.Resolve(cfg.ClientID, idPaths)
	if err != nil {
		logger.Errorf("%v", err)
		os.Exit(1)
	}
	if !persisted {
		logger.Warnf("client ID не сохранён ни по одному пути (%v) - будет новым при следующем запуске", idPaths)
	}
	cfg.ClientID = id
	logger.Infof("Client ID: %s", cfg.ClientID)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	signalChan := make(chan os.Signal, 1)
	signal.Notify(signalChan, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		<-signalChan
		logger.Infof("Terminating...")
		cancel()
		select {
		case <-signalChan:
		case <-time.After(5 * time.Second):
		}
		logger.Errorf("Exit...")
		cancel()
		os.Exit(1)
	}()

	var vkAccount *vk.Account
	if cfg.Provider.Name == config.ProviderVK {
		vkAccount, err = initVKAccount(cfg, logger)
		if err != nil {
			logger.Errorf("%v", err)
			os.Exit(1)
		}
	}

	deps := session.Deps{Logger: logger, VKAccount: vkAccount}
	if os.Getenv("FREETURN_TRAFFIC_STATS") == "1" {
		deps.Options.Traffic = true
	}
	sess, err := session.New(cfg, deps)
	if err != nil {
		logger.Errorf("%v", err)
		os.Exit(1)
	}

	if deps.Options.Traffic {
		statsCtx, cancelStats := context.WithCancel(ctx)
		defer cancelStats()
		go reportTrafficLoop(statsCtx, sess, logger)
	}

	if err := sess.Run(ctx); err != nil {
		switch {
		case errors.Is(err, vk.ErrSessionRequired), errors.Is(err, vk.ErrSessionExpired):
			logger.Errorf("сессия VK истекла или отклонена - обновите куки через VK_COOKIES или -vk-cookies-file: %v", err)
		case errors.Is(err, udprelay.ErrFatal):
			logger.Errorf("fatal: %v", err)
		default:
			logger.Errorf("%v", err)
		}
		os.Exit(1)
	}
}

// initVKAccount загружает веб-сессию VK из -vk-cookies-file, VK_COOKIES или statedir.
func initVKAccount(cfg *config.Client, logger logx.Logger) (*vk.Account, error) {
	initial, statePaths, err := resolveVKSession(cfg.VK.CookiesFile, logger)
	if err != nil {
		return nil, err
	}
	return vk.NewAccount(vk.AccountConfig{
		Platform:          string(cfg.VK.Platform),
		FingerprintSeed:   cfg.ClientID,
		StatePaths:        statePaths,
		KeepStateOnExpire: cfg.VK.CookiesFile != "",
		Initial:           initial,
		Log:               logger,
	}), nil
}

func resolveVKSession(cookiesFile string, logger logx.Logger) (vk.SessionData, []string, error) {
	if cookiesFile != "" {
		s, err := vk.LoadSessionFile(cookiesFile)
		if err != nil {
			return vk.SessionData{}, nil, fmt.Errorf("vk session file %q: %w", cookiesFile, err)
		}
		return s, []string{cookiesFile}, nil
	}

	paths := vk.DefaultSessionPaths()
	if envCookies := strings.TrimSpace(os.Getenv("VK_COOKIES")); envCookies != "" {
		s, err := vk.ParseSessionInput(envCookies)
		if err != nil {
			return vk.SessionData{}, nil, fmt.Errorf("VK_COOKIES: %w", err)
		}
		if envUA := strings.TrimSpace(os.Getenv("VK_USER_AGENT")); envUA != "" && !strings.ContainsAny(envUA, "\r\n") {
			s.UserAgent = envUA
		}
		if !vk.SaveSession(paths, s) {
			logger.Warnf("сессия VK не сохранена на диск (%v)", paths)
		}
		return s, paths, nil
	}

	s, ok := vk.LoadSession(paths)
	if !ok {
		return vk.SessionData{}, nil, fmt.Errorf(
			"сессия VK не найдена: задайте переменную окружения VK_COOKIES или флаг -vk-cookies-file (куки из браузера с vk.ru)",
		)
	}
	return s, paths, nil
}

func reportTrafficLoop(ctx context.Context, sess *session.Session, logger logx.Logger) {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()

	var prevTx, prevRx uint64
	var wasMoving bool
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			snap := sess.Snapshot()
			moved := snap.TxTotal != prevTx || snap.RxTotal != prevRx
			if moved || wasMoving {
				prevTx, prevRx = snap.TxTotal, snap.RxTotal
				wasMoving = moved
				logger.Infof("[TRAFFIC] tx=%d rx=%d", snap.TxTotal, snap.RxTotal)
			}
		}
	}
}
