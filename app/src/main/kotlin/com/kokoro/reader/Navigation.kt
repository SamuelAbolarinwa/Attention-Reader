package com.kokoro.reader

sealed class Screen(val route: String) {
    object Library : Screen("library")
    object TextInput : Screen("text_input")
    object Settings : Screen("settings")
    object ModelManagement : Screen("model_management")
    object Diagnostics : Screen("diagnostics")
    data class Voices(val returnToSettings: Boolean = false) : Screen("voices")
    data class Reader(val documentId: String) : Screen("reader/$documentId") {
        companion object {
            const val ROUTE_PATTERN = "reader/{documentId}"
        }
    }
}

