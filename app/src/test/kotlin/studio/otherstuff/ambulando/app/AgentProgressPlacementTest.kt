package studio.otherstuff.ambulando.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentProgressPlacementTest {
    @Test fun centresAcrossMessageWithOrWithoutReactions() {
        assertEquals(110 to false, sessionPlacement(320, 0, 100))
        assertEquals(110 to false, sessionPlacement(320, 88, 100))
    }

    @Test fun shiftsOnlyAsNeededThenWrapsWhenCrowded() {
        assertEquals(120 to false, sessionPlacement(220, 120, 100))
        assertEquals(60 to true, sessionPlacement(220, 121, 100))
    }
}
