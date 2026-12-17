package com.lume.app.data.source

import org.junit.Assert.assertTrue
import org.junit.Test

class ComicsModuleSourceRegistrationTest {
    @Test
    fun phaseThreeBuiltInSourcesHaveNativeFactories() {
        val phaseThree = setOf(
            SourceEngines.JMCOMIC,
            SourceEngines.PICACOMIC,
            SourceEngines.COPYMANGA,
            SourceEngines.WNACG,
        )
        assertTrue("all Phase 3 source engines are known to the registry", phaseThree.all(SourceEngines::isKnown))
        assertTrue("all Phase 3 source engines are wired", ComicsModule.engines.keys.containsAll(phaseThree))
    }
}
