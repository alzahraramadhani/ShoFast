package com.shofast.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

object ShoFastShapeTokens {
    val Card = RoundedCornerShape(20.dp)
    val Input = RoundedCornerShape(14.dp)
    val CtaButton = RoundedCornerShape(14.dp)
    val Pill = RoundedCornerShape(50)
    val FloatingNavPill = RoundedCornerShape(32.dp)
}

val ShoFastShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = ShoFastShapeTokens.Input,
    medium = ShoFastShapeTokens.Card,
    large = RoundedCornerShape(24.dp),
    extraLarge = ShoFastShapeTokens.FloatingNavPill,
)
