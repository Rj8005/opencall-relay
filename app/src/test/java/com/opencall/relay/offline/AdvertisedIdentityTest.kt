package com.opencall.relay.offline

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AdvertisedIdentityTest {
    @Test fun defaultNameIsGeneric() = assertEquals("OpenCall user", OfflineIdentity.DEFAULT_DISPLAY_NAME)

    @Test fun otherBeaconFormatsOnlyBehindTheFlag() {
        assertArrayEquals(arrayOf(MeshBleBeacon.Format.OCP_NATIVE), MeshBleBeacon.rotationFormats(false))
        assertArrayEquals(MeshBleBeacon.Format.values(), MeshBleBeacon.rotationFormats(true))
    }
}
