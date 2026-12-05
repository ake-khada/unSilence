package com.unsilence.app.domain.model

enum class AppTextSize(val factor: Float) {
    Smaller(0.85f),
    Default(1f),
    Larger(1.15f);

    companion object {
        fun fromStored(value: String?): AppTextSize = entries.firstOrNull { it.name == value } ?: Default
    }
}
