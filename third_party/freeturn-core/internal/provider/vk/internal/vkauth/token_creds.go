package vkauth

import (
	"context"
	"fmt"

	"github.com/LiTarPc/fturn-core/internal/provider/vk/internal/browserprofile"

	tlsclient "github.com/bogdanfinn/tls-client"
)

func (c *Client) fetchTurnCreds(
	ctx context.Context,
	httpClient tlsclient.HttpClient,
	profile browserprofile.Profile,
	streamID int,
	link, token2, sessionKey string,
) (user, pass string, addresses []string, err error) {
	data := fmt.Sprintf(
		"joinLink=%s&isVideo=false&protocolVersion=5&capabilities=2F7F&anonymToken=%s&method=vchat.joinConversationByLink&format=JSON&application_key=CGMMEJLGDIHBABABA&session_key=%s",
		link, token2, sessionKey,
	)
	resp, err := c.doRequest(ctx, httpClient, profile, data, "https://calls.okcdn.ru/fb.do")
	if err != nil {
		return "", "", nil, err
	}

	user, pass, addresses, err = parseTurnServer(resp)
	if err != nil {
		return "", "", nil, err
	}

	c.log.Debugf("[STREAM %d] [Messenger Auth] TURN urls (%d total):", streamID, len(addresses))
	for i, u := range addresses {
		c.log.Debugf("[STREAM %d] [Messenger Auth]   [%d] %v", streamID, i, u)
	}
	return user, pass, addresses, nil
}
