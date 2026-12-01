// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Platform identity: light chrome, ink #0B100D, accent #C2410C. High contrast for sunlight. */
public object TimbereyeColors {
    public val Ink: Color = Color(0xFF0B100D)
    public val Accent: Color = Color(0xFFC2410C)
    public val Paper: Color = Color(0xFFF7F6F2)
    public val Surface: Color = Color(0xFFFFFFFF)
    public val Muted: Color = Color(0xFF4A524D)
    public val Line: Color = Color(0xFFD9D6CE)
    public val Ok: Color = Color(0xFF166534)
    public val Warn: Color = Color(0xFF9A3412)
    public val Error: Color = Color(0xFFB91C1C)
}

/** Minimum touch target for gloved, one-handed use (above Material's 48 dp). */
public val LargeTouchTarget: androidx.compose.ui.unit.Dp = 64.dp

@Composable
public fun TimbereyeTheme(content: @Composable () -> Unit) {
    val colors = lightColorScheme(
        primary = TimbereyeColors.Accent, onPrimary = Color.White,
        secondary = TimbereyeColors.Ink, onSecondary = Color.White,
        background = TimbereyeColors.Paper, onBackground = TimbereyeColors.Ink,
        surface = TimbereyeColors.Surface, onSurface = TimbereyeColors.Ink,
        surfaceVariant = TimbereyeColors.Paper, onSurfaceVariant = TimbereyeColors.Muted,
        outline = TimbereyeColors.Line, error = TimbereyeColors.Error,
        // Material 3 tints dialogs, menus and containers from its default purple palette unless these are set.
        surfaceTint = TimbereyeColors.Surface,
        surfaceContainerLowest = TimbereyeColors.Surface, surfaceContainerLow = TimbereyeColors.Surface,
        surfaceContainer = TimbereyeColors.Surface, surfaceContainerHigh = TimbereyeColors.Surface,
        surfaceContainerHighest = TimbereyeColors.Paper, surfaceBright = TimbereyeColors.Surface, surfaceDim = TimbereyeColors.Paper,
        primaryContainer = Color(0xFFFDE7DC), onPrimaryContainer = TimbereyeColors.Ink,
        secondaryContainer = TimbereyeColors.Paper, onSecondaryContainer = TimbereyeColors.Ink,
        tertiary = TimbereyeColors.Accent, onTertiary = Color.White,
        tertiaryContainer = Color(0xFFFDE7DC), onTertiaryContainer = TimbereyeColors.Ink,
        outlineVariant = TimbereyeColors.Line, scrim = Color.Black,
    )
    val type = Typography(
        headlineSmall = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = TimbereyeColors.Ink),
        titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = TextStyle(fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = TextStyle(fontSize = 18.sp, lineHeight = 25.sp),
        bodyMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp),
        labelLarge = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
    )
    MaterialTheme(colorScheme = colors, typography = type, content = content)
}
