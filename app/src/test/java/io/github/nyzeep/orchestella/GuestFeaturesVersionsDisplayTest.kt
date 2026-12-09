package io.github.nyzeep.orchestella

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W02·04: the feature card renders the exact guest package versions reported
 * by the feature session (profilectl persists `versions` on install/start
 * verification). Robolectric runner: the payload is parsed with
 * {@code org.json.JSONObject}, which the plain JVM android.jar stub does not
 * carry (same discipline as DesktopSessionCoordinatorTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuestFeaturesVersionsDisplayTest {

    @Test
    fun labwcReportsFirstFrameWaitSeparatelyFromAConfirmedFrame() {
        val payload = org.json.JSONObject(
            """{"profile":"desktop-labwc","state":"awaiting-frame","phase":"host-frame-confirmation",
                "reason":"awaiting-host-frame"}""",
        )
        val waiting = GuestFeaturesRecoveryPolicy.formatStatus(payload).first
        assertTrue(waiting.startsWith("状态：等待手机显示首帧"))
        assertFalse(waiting.contains("首帧已确认"))

        payload.put("state", "ready").put("phase", "host-frame-confirmed").put("reason", "none")
        assertTrue(GuestFeaturesRecoveryPolicy.formatStatus(payload).first.startsWith("状态：首帧已确认"))
    }

    @Test
    fun formatStatus_rendersDeterministicVersionsLineFromPayload() {
        val payload = org.json.JSONObject(
            """{"version":1,"profile":"docker-engine","state":"ready","installed":true,
                "reason":"none",
                "versions":{"docker.io":"26.1.5+dfsg1-9+deb13u1+b1","containerd":"1.7.24~ds1-6+deb13u1","docker-cli":"26.1.5+dfsg1-9+deb13u1+b1","runc":"1.1.15+ds1-2+deb13u1"}}""",
        )
        val (text, needsRecovery) = GuestFeaturesRecoveryPolicy.formatStatus(payload)
        assertFalse(needsRecovery)
        // Keys render in sorted order with their exact guest package versions.
        assertTrue(
            text.contains(
                "版本：containerd 1.7.24~ds1-6+deb13u1 · docker-cli 26.1.5+dfsg1-9+deb13u1+b1 · " +
                    "docker.io 26.1.5+dfsg1-9+deb13u1+b1 · runc 1.1.15+ds1-2+deb13u1",
            ),
        )
        assertTrue(text.startsWith("状态：ready"))
    }

    @Test
    fun formatStatus_omitsVersionsLineOnOldDisksWithoutVersions() {
        val payload = org.json.JSONObject(
            """{"version":1,"profile":"docker-engine","state":"installed","installed":true,
                "reason":"none"}""",
        )
        val (text, _) = GuestFeaturesRecoveryPolicy.formatStatus(payload)
        assertFalse(text.contains("版本："))
        assertTrue(text.contains("状态：installed"))
    }
}
