/*
 * Copyright (C) 2026 The Evolution X Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.qs.panels.data.repository

import android.content.Context
import android.content.om.OverlayManager
import android.os.UserHandle
import android.provider.Settings
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.qs.panels.shared.model.QsMyTheme
import com.android.systemui.qs.panels.shared.model.QsPanelStyle
import com.android.systemui.qs.panels.shared.model.QsStyle
import com.android.systemui.qs.panels.shared.model.QsTweaks
import com.android.systemui.qs.panels.shared.model.QsTweaksCodec
import com.android.systemui.shared.settings.data.repository.SystemSettingsRepository
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The QS panel style and the options that go with it, as state. Everything that draws a style, or
 * lays out for one, follows these flows, so that a style change applies without restarting
 * SystemUI.
 *
 * The flows start at the value the settings hold, so the first frame already has the right style.
 */
@SysUISingleton
class QsPanelStyleRepository
@Inject
constructor(
    @Application private val context: Context,
    @Application private val scope: CoroutineScope,
    @Background private val bgDispatcher: CoroutineDispatcher,
    private val systemSettings: SystemSettingsRepository,
) {
    /** The selected [QsPanelStyle]. */
    val style: StateFlow<QsPanelStyle> =
        systemSettings
            .intSetting(Settings.System.QS_PANEL_STYLE, QsPanelStyle.COLOROS.value)
            .map { QsPanelStyle.of(it) }
            .distinctUntilChanged()
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                QsPanelStyle.of(readInt(Settings.System.QS_PANEL_STYLE, QsPanelStyle.COLOROS.value)),
            )

    /** The look of the Remix panel style, a [QsStyle]. */
    val remixStyle: StateFlow<QsStyle> =
        systemSettings
            .intSetting(QsStyle.SETTING, QsStyle.STOCK.value)
            .map { QsStyle.of(it) }
            .distinctUntilChanged()
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                QsStyle.of(readIntByName(QsStyle.SETTING, QsStyle.STOCK.value)),
            )

    /** The changes made to each Remix look, by the look's value, saved as JSON. */
    private val tweakStore =
        MutableStateFlow(QsTweaksCodec.parseStore(readString(QsTweaksCodec.SETTING)))
    private var saveTweaksJob: Job? = null

    /** The changes made to the selected Remix look. */
    val tweaks: StateFlow<QsTweaks> =
        combine(remixStyle, tweakStore) { look, store -> store[look.value] ?: QsTweaks() }
            .distinctUntilChanged()
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                tweakStore.value[remixStyle.value.value] ?: QsTweaks(),
            )

    /** The looks the person saved, each a Remix look with its changes. */
    val myThemes: StateFlow<List<QsMyTheme>> =
        systemSettings
            .stringSetting(QsTweaksCodec.MY_THEMES_SETTING)
            .map { QsTweaksCodec.parseMyThemes(it) }
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                QsTweaksCodec.parseMyThemes(readString(QsTweaksCodec.MY_THEMES_SETTING)),
            )

    init {
        // HiruOS 1.7: factory default is the ColorOS panel (already in the
        // selector), split shade, Liquid Glass and Dynamic Island on.
        // Migrate once so a persisted style from an older build (incl. the
        // removed iOS panel, value 8) cannot win.
        try {
            val resolver = context.contentResolver
            if (Settings.System.getInt(resolver, "hiruos_qs_migrated_v17", 0) != 1) {
                Settings.System.putInt(resolver, "hiruos_qs_migrated_v17", 1)
                Settings.System.putInt(
                    resolver, Settings.System.QS_PANEL_STYLE, QsPanelStyle.COLOROS.value
                )
                Settings.System.putInt(resolver, Settings.System.QS_DUAL_SHADE, 1)
                Settings.Secure.putInt(resolver, Settings.Secure.DUAL_SHADE, 1)
                Settings.Secure.putInt(resolver, "liquid_glass", 1)
                Settings.Secure.putInt(resolver, "liquid_glass_slider_style", 1)
                Settings.Secure.putInt(resolver, "qs_blur_enabled", 1)
                Settings.System.putInt(
                    resolver, Settings.System.STATUS_BAR_SHOW_DYNAMIC_ISLAND, 1
                )
            }
            // HiruOS 1.9: janelas de forma livre (freeform) ligadas por
            // padrao, uma vez so. A feature ja e declarada nas permissions
            // (product + system); isto cobre dirty flash onde o setting
            // global ainda nao existe. Vale apos reiniciar.
            // Sem trava de flag: escreve sempre. A flag-first anterior podia
            // marcar migrado sem o setting global ter sido gravado.
            Settings.Global.putInt(
                resolver,
                Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT,
                1
            )
            Settings.System.putInt(resolver, "hiruos_freeform_migrated_v21", 1)
            // HiruOS 1.3: padrao OneUI na barra de navegacao e formato Samsung
            // nos icones, uma vez so (depois vale a escolha no seletor).
            if (Settings.System.getInt(resolver, "hiruos_overlay_migrated_v14", 0) != 1) {
                Settings.System.putInt(resolver, "hiruos_overlay_migrated_v14", 1)
                val om = context.getSystemService(OverlayManager::class.java)
                // Only touch an overlay that exists and is not already on:
                // re-enabling fires a config change that restarts SystemUI.
                for (pkg in listOf(
                    "com.android.system.navbar.oneui",
                    "com.android.theme.icon.samsung",
                )) {
                    try {
                        val info = om?.getOverlayInfo(pkg, UserHandle.SYSTEM)
                        if (info != null && !info.isEnabled) {
                            om.setEnabledExclusiveInCategory(pkg, UserHandle.SYSTEM)
                        }
                    } catch (e: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            // Defaults in the flows above still apply.
        }
        scope.launch {
            systemSettings.stringSetting(QsTweaksCodec.SETTING).collect { saved ->
                // An unsaved edit is newer than what the setting holds.
                if (saveTweaksJob?.isActive != true) {
                    tweakStore.value = QsTweaksCodec.parseStore(saved)
                }
            }
        }
    }

    /** Picks the look of the Remix panel style. */
    fun setRemixStyle(style: QsStyle) {
        scope.launch { systemSettings.setInt(QsStyle.SETTING, style.value) }
    }

    /** Changes the selected Remix look. Quick edits, like a slider drag, are saved together. */
    fun editTweaks(edit: (QsTweaks) -> QsTweaks) {
        val look = remixStyle.value.value
        tweakStore.update { store ->
            val tweaks = edit(store[look] ?: QsTweaks())
            if (tweaks == QsTweaks()) store - look else store + (look to tweaks)
        }
        saveTweaks()
    }

    /** Takes every change of the selected Remix look away. */
    fun resetTweaks() = editTweaks { QsTweaks() }

    /** The selected Remix look with its changes, as a theme called [name]. */
    fun currentAsMyTheme(name: String): QsMyTheme =
        QsMyTheme(name, remixStyle.value, tweaks.value)

    fun saveMyTheme(name: String) {
        writeMyThemes(myThemes.value + currentAsMyTheme(name))
    }

    fun deleteMyTheme(theme: QsMyTheme) {
        writeMyThemes(myThemes.value - theme)
    }

    /** Switches to the look of [myTheme] and gives it those changes. */
    fun applyMyTheme(myTheme: QsMyTheme) {
        tweakStore.update { store ->
            if (myTheme.tweaks == QsTweaks()) {
                store - myTheme.style.value
            } else {
                store + (myTheme.style.value to myTheme.tweaks)
            }
        }
        saveTweaks()
        setRemixStyle(myTheme.style)
    }

    private fun writeMyThemes(themes: List<QsMyTheme>) {
        val json = QsTweaksCodec.writeMyThemes(themes)
        scope.launch {
            withContext(bgDispatcher) {
                try {
                    Settings.System.putStringForUser(
                        context.contentResolver,
                        QsTweaksCodec.MY_THEMES_SETTING,
                        json,
                        UserHandle.USER_CURRENT,
                    )
                } catch (_: Throwable) {
                    // The list stays as it was.
                }
            }
        }
    }

    private fun saveTweaks() {
        saveTweaksJob?.cancel()
        saveTweaksJob =
            scope.launch {
                delay(SAVE_TWEAKS_DELAY_MS)
                val json = QsTweaksCodec.writeStore(tweakStore.value)
                withContext(bgDispatcher) {
                    try {
                        Settings.System.putStringForUser(
                            context.contentResolver,
                            QsTweaksCodec.SETTING,
                            json,
                            UserHandle.USER_CURRENT,
                        )
                    } catch (_: Throwable) {
                        // The edit stays on screen, and is saved with the next one.
                    }
                }
            }
    }

    /** Whether the Nothing style takes the Nothing OS 5.0 palette, which is any but 0. */
    val nothingOsColors: StateFlow<Boolean> =
        systemSettings
            .intSetting(Settings.System.QS_NOTHING_COLOR_STYLE, 1)
            .map { it != 0 }
            .distinctUntilChanged()
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                readInt(Settings.System.QS_NOTHING_COLOR_STYLE, 1) != 0,
            )

    /** Whether the media card of the ColorOS style fills with the album art. */
    val colorOSMediaArtFill: StateFlow<Boolean> =
        systemSettings
            .intSetting(Settings.System.QS_COLOROS_MEDIA_ART_FILL, 0)
            .map { it != 0 }
            .distinctUntilChanged()
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                readInt(Settings.System.QS_COLOROS_MEDIA_ART_FILL, 0) != 0,
            )

    private fun readIntByName(name: String, default: Int): Int = readInt(name, default)

    private fun readString(name: String): String? =
        try {
            Settings.System.getStringForUser(
                context.contentResolver,
                name,
                UserHandle.USER_CURRENT,
            )
        } catch (_: Throwable) {
            null
        }

    private fun readInt(name: String, default: Int): Int =
        try {
            Settings.System.getIntForUser(
                context.contentResolver,
                name,
                default,
                UserHandle.USER_CURRENT,
            )
        } catch (_: Throwable) {
            default
        }

    private companion object {
        const val SAVE_TWEAKS_DELAY_MS = 300L
    }
}
