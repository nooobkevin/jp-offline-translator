package io.github.nooobkevin.jpoffline

internal interface TranslationEngine<Setup> {
    val id: Int
    fun supports(setup: Setup): Boolean
}

internal interface BlockingTranslationEngine<Setup, Preparation, Input, Output> : TranslationEngine<Setup> {
    fun prepare(setup: Setup): Preparation
    fun translate(input: Input): Output
}

internal interface SuspendingTranslationEngine<Setup, Preparation, Input, Output> : TranslationEngine<Setup> {
    suspend fun prepare(setup: Setup): Preparation
    suspend fun translate(input: Input): Output
}

internal fun <Setup, Engine : TranslationEngine<Setup>> selectTranslationEngine(
    engines: List<Engine>,
    setup: Setup,
): Engine? = engines.firstOrNull { it.supports(setup) }
