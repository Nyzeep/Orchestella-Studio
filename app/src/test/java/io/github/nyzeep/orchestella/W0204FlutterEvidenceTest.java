package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.W0204FlutterEvidence.State;
import java.util.List;
import org.junit.Test;

public final class W0204FlutterEvidenceTest {
    private static final String READY = "服务运行中，已通过容器运行验证。";
    private static final String INSTALLED = "已安装。启动时会联网验证容器运行环境。";

    @Test
    public void actualStatusAndPackageVersionAreIndependent() {
        var card = W0204FlutterEvidence.read(List.of("Docker Engine", INSTALLED, "docker.io 1:26.1.5+dfsg1-9", "启动"));
        assertEquals(State.INSTALLED, card.state());
        assertEquals("docker.io 1:26.1.5+dfsg1-9", card.version());
        assertEquals(INSTALLED + "\n" + card.version(), card.rendered());
        assertEquals("", W0204FlutterEvidence.read(List.of(INSTALLED, "docker.io ")).version());
        assertEquals(State.READY, W0204FlutterEvidence.read(List.of(READY)).state());
    }

    @Test
    public void activeDaemonAndOldProgressCannotProveReadiness() {
        var active = W0204FlutterEvidence.read(List.of("上次进度：" + READY,
                "后台服务已运行（尚未完成容器验证）。点击“启动”执行完整验证，或点击“停止”关闭服务。"));
        assertEquals(State.ACTIVE, active.state());
        assertEquals(State.PENDING, W0204FlutterEvidence.read(List.of("上次进度：" + READY,
                "正在验证容器网络…", "取消任务", "停止", "docker.io 28.0.0")).state());
        assertEquals(State.PENDING, W0204FlutterEvidence.read(List.of("正在取消任务…")).state());
        assertEquals(State.CANCELLED, W0204FlutterEvidence.read(List.of("任务已取消。")).state());
    }

    @Test
    public void onlyActualRejectionsAndFailureReasonsCount() {
        String failure = "容器 DNS 解析失败（container-network-failed）";
        var failed = W0204FlutterEvidence.read(List.of(failure, "重试安装"));
        assertEquals(State.FAILED, failed.state());
        assertEquals(failure, failed.status());
        assertEquals(State.UNSUPPORTED, W0204FlutterEvidence.read(List.of("此实例不支持 Docker Engine。请检查配置。")).state());
        assertEquals(State.PENDING, W0204FlutterEvidence.read(List.of("上次进度：" + failure)).state());
        assertEquals(State.PENDING, W0204FlutterEvidence.read(List.of()).state());
    }

    @Test(expected = AssertionError.class)
    public void ambiguousStatusesNeverPass() {
        W0204FlutterEvidence.read(List.of(READY, INSTALLED));
    }

    @Test
    public void officialMirrorMustBeIsolatedAndSigned() {
        String ubuntu = "https://ports.ubuntu.com/ubuntu-ports";
        String debian = "https://deb.debian.org/debian";
        assertTrue(W0204FlutterEvidence.matchesMirror("debian", debian));
        assertTrue(W0204FlutterEvidence.matchesMirror("ubuntu", ubuntu));
        assertFalse(W0204FlutterEvidence.matchesMirror("ubuntu", ubuntu + "\n" + debian));
        assertFalse(W0204FlutterEvidence.matchesMirror("debian", debian + "\nhttps://mirrors.aliyun.com"));
        assertFalse(W0204FlutterEvidence.matchesMirror("ubuntu", "trusted=yes " + ubuntu));
    }
}
