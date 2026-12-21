package kar.tortube

import kar.tortube.mesh.MeshRelayStore
import kar.tortube.mesh.TorTubeMesh
import kar.tortube.mesh.WssSwarmSignaler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class FlavorPolicyTest {

    @Test
    fun meshProtocolAndIdAreBumpedToV2() {
        assertEquals("tortube:mesh:v2", TorTubeMesh.MESH_PROTOCOL_ID)
        assertEquals("TTv2", String(TorTubeMesh.MAGIC, StandardCharsets.US_ASCII))
        assertEquals("TTv2:", WssSwarmSignaler.SDP_PREFIX)
        assertTrue(MeshRelayStore.CURRENT_STORE_SCHEMA_VERSION >= 2)
    }

    @Test
    fun flavorIdentityAndDefaultTabMatchPolicy() {
        val state = UiState()
        if (BuildConfig.PERSONAL) {
            assertEquals("com.karmugilen.tortube.personal", BuildConfig.APPLICATION_ID)
            assertEquals(MainTab.Home, state.activeTab)
            assertTrue(BuildConfig.SHOW_PEER_COUNT)
        } else {
            assertEquals("com.karmugilen.tortube", BuildConfig.APPLICATION_ID)
            assertEquals(MainTab.Search, state.activeTab)
        }
    }
}
