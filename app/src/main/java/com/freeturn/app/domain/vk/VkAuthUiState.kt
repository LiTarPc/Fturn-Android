package com.freeturn.app.domain.vk

/**
 * Состояние аккаунт-режима VK: какое окно входа показать пользователю.
 *
 * VK 02.12.2026 закрыл анонимный вход в звонки (error_code 960/9005),
 * поэтому без аккаунта подключить прокси нельзя. Ядро при этом не
 * останавливается: оно объявляет маркер VK_AUTH_REQUIRED и ретраит join,
 * перечитывая файл сессии.
 *
 * IDLE          — окно не требуется;
 * ANON_DISABLED — впервые нужен вход в VK (анонимный вход закрыт);
 * REAUTH        — веб-сессия VK просрочена, нужен повторный вход; тихий
 *                refresh (снятие кук с CookieManager) уже пробовался.
 */
data class VkAuthUiState(
    val phase: Phase = Phase.IDLE,
    val reason: String = "",
) {
    enum class Phase { IDLE, ANON_DISABLED, REAUTH }

    val dialogVisible: Boolean get() = phase != Phase.IDLE
}
