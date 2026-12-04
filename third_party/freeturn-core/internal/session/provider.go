package session

import (
	"fmt"
	"net"

	"github.com/LiTarPc/fturn-core/internal/config"
	"github.com/LiTarPc/fturn-core/internal/logx"
	"github.com/LiTarPc/fturn-core/internal/provider"
	"github.com/LiTarPc/fturn-core/internal/provider/multi"
	"github.com/LiTarPc/fturn-core/internal/provider/vk"
)

// buildProvider создаёт provider.Provider с единым vk.Account на все ссылки сессии.
func buildProvider(
	cfg *config.Client,
	dialer net.Dialer,
	account *vk.Account,
	logger logx.Logger,
	total int,
) (provider.Provider, *vk.Account, error) {
	switch cfg.Provider.Name {
	case config.ProviderVK:
		if len(cfg.VK.Links) == 0 {
			return nil, nil, fmt.Errorf("messenger: no links configured")
		}
		if account == nil {
			account = vk.NewAccount(vk.AccountConfig{
				Dialer:          dialer,
				Platform:        string(cfg.VK.Platform),
				FingerprintSeed: cfg.ClientID,
				StatePaths:      vk.DefaultSessionPaths(),
				Log:             logger,
			})
		} else {
			account.SetDialer(dialer)
		}

		newVK := func(link string) (provider.Provider, error) {
			return vk.New(vk.Config{
				Link:            link,
				Account:         account,
				StreamsPerCache: cfg.VK.StreamsPerCred,
				Log:             logger,
			})
		}
		if len(cfg.VK.Links) == 1 {
			p, err := newVK(cfg.VK.Links[0])
			return p, account, err
		}
		providers := make([]provider.Provider, 0, len(cfg.VK.Links))
		for i, link := range cfg.VK.Links {
			p, err := newVK(link)
			if err != nil {
				return nil, nil, fmt.Errorf("messenger provider [%d]: %w", i, err)
			}
			providers = append(providers, p)
		}
		logger.Infof("multi-provider: %d messenger links, %d total streams", len(providers), total)
		return multi.New(providers), account, nil
	default:
		return nil, nil, fmt.Errorf("unknown provider %q", cfg.Provider.Name)
	}
}
