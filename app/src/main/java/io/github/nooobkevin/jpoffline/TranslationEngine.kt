package io.github.nooobkevin.jpoffline

internal interface TranslationEngine<Setup, Preparation, Input, Output> {
    val id: Int
    fun supports(setup: Setup): Boolean
    fun prepare(setup: Setup): Preparation
    fun translate(input: Input): Output
}

internal fun <Setup, Preparation, Input, Output> selectTranslationEngine(
    engines: List<TranslationEngine<Setup, Preparation, Input, Output>>,
    setup: Setup,
): TranslationEngine<Setup, Preparation, Input, Output>? = engines.firstOrNull { it.supports(setup) }
