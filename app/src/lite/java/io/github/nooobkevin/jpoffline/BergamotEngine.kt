package io.github.nooobkevin.jpoffline

internal class BergamotEngine : LiteEngine {
    override val id = 2

    override fun supports(setup: LiteTarget) = false

    override suspend fun prepare(setup: LiteTarget): Set<LanguagePack> = emptySet()

    override suspend fun translate(input: LiteInput): LiteResult =
        error("Bergamot is a host-only prototype; no Android runtime or models are installed.")
}
