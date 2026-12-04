package com.freeturn.app.domain.vk

/**
 * Состояние аккаунт-режима VK: какое окно входа показать пользователю.
 *
 * VK 02.12.2026 закрыл анонимный вход в звонки (error_code 960/9005),
 * поэтому без аккаунта подключить прокси нельзя.
 *
 * IDLE          — окно не требуется;
 * ANON_DISABLED — ядро остановлено, нужен первый вход в VK;
 * REAUTH        — токен VK просрочен/невалиден, ядро быстро ретраит и
 *                перечитает обновлённый файл токена.
 */
data class VkAuthUiState(
    val phase: Phase = Phase.IDLE,
    val reason: String = "",
) {
    enum class Phase { IDLE, ANON_DISABLED, REAUTH }

    val dialogVisible: Boolean get() = phase != Phase.IDLE
}
