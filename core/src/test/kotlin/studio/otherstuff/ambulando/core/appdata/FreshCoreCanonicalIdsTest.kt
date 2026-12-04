package studio.otherstuff.ambulando.core.appdata

import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

class FreshCoreCanonicalIdsTest {
    @Test fun goldenIdsStayCanonicalAcrossTransportSignerAndParticipantOrder() {
        val workspace="00000000-0000-4000-8000-000000000001"
        val app="npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5"
        val first="npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d"
        val second="npub1ccz8l9zpa47k6vz9gphftsrumpw80rjt3nhnefat4symjhrsnmjs38mnyd"
        assertEquals("c805f036-4e7f-32b7-95db-9ced57e98597",FreshCoreCanonicalIds.directMessage(workspace,app,listOf(first)))
        assertEquals("882355c5-3374-32f2-9764-7ee98f0b1d02",FreshCoreCanonicalIds.directMessage(workspace,app,listOf(first,second)))
        val https=WorkspaceBoundary("https://one.example",first,app,workspace)
        val fips=WorkspaceBoundary("http://peer.fips:443",second,app,workspace)
        assertNotEquals(https.id,fips.id)
        assertEquals(FreshCoreCanonicalIds.directMessage(https.workspaceId,https.appNpub,listOf(first,second)),FreshCoreCanonicalIds.directMessage(fips.workspaceId,fips.appNpub,listOf(second,first)))
        assertEquals(FreshCoreCanonicalIds.lineage(https.workspaceId,https.appNpub,"channel:message:object"),FreshCoreCanonicalIds.lineage(fips.workspaceId,fips.appNpub,"channel:message:object"))
    }
}
