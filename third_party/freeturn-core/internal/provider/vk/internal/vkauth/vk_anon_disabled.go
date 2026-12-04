package vkauth

import (
	"fmt"
	"regexp"
	"strings"
	"sync"
)

// VK закрыл анонимный вход в звонки (02.12.2026): VK Calls отвечает
// error_code=960, legacy-путь — error_code=9005, оба с текстом
// "Call requires auth: anonymous calls are disabled". Это не «мёртвая
// ссылка»: звонок жив, просто в него нельзя зайти без аккаунта VK.
var vkAnonDisabledCodeRe = regexp.MustCompile(`error_code[=:]\s*(960|9005)\b`)

// IsVkAnonDisabledError распознаёт отказ VK на анонимный вход по тексту
// ошибки (HTTP-ответ уже разобран вызывающим, текст - как в логах).
func IsVkAnonDisabledError(err error) bool {
	if err == nil {
		return false
	}
	text := strings.ToLower(err.Error())
	return strings.Contains(text, "anonymous calls are disabled") ||
		vkAnonDisabledCodeRe.MatchString(text)
}

// vkAnonDisabledFromAPIError то же самое для разобранных error-объектов
// VK API ({error_code, error_msg}) - раньше, чем ответ уйдёт в текст.
func vkAnonDisabledFromAPIError(errObj map[string]any) bool {
	code := 0
	if f, ok := errObj["error_code"].(float64); ok {
		code = int(f)
	}
	if code == 960 || code == 9005 {
		return true
	}
	msg, _ := errObj["error_msg"].(string)
	return strings.Contains(strings.ToLower(msg), "anonymous calls are disabled")
}

var vkAnonDisabledOnce sync.Once

// AnnounceVkAnonDisabled один раз сообщает приложению, что без аккаунта
// подключиться нельзя: строка VK_ANON_DISABLED| уходит в stdout рядом с
// FTURN_EVENT-строками (парсит CoreLogParser) + человекочитаемый лог.
func (c *Client) AnnounceVkAnonDisabled() {
	vkAnonDisabledOnce.Do(func() {
		c.log.Errorf("[VK Auth] VK закрыл анонимный вход в звонки - нужен вход через аккаунт VK")
		fmt.Println("VK_ANON_DISABLED|")
	})
}
