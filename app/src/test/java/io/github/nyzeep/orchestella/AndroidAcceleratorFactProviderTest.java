package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.PowerManager;
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator.AvfModeFacts;
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator.AvfStatus;
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator.PermissionState;
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator.VmSupport;
import io.github.nyzeep.orchestella.runtime.capability.AvfPlatformFacts;
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorFacts;
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorImageManifest;
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.BatteryState;
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.PvmCompilerManifest;
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.ThermalState;
import java.util.List;
import java.util.Optional;
import org.junit.Test;

/** AX-08: the Android fact provider maps existing seams and never guesses. */
public final class AndroidAcceleratorFactProviderTest {
    private static final Optional<AcceleratorImageManifest> IMAGE =
            Optional.of(AcceleratorImageManifest.of("aarch64-linux-gnu"));

    /** A schema-1 payload manifest, assembled without any hex literal. */
    private static final String PAYLOAD_JSON = "{"
            + "\"schema\":1,"
            + "\"compiler_version\":\"22.1.8\","
            + "\"target_triple\":\"aarch64-unknown-linux-android\","
            + "\"vcpu_topology\":\"one_cpu\","
            + "\"memory_mib\":2048,"
            + "\"payload_binary\":\"libpvm_compiler_payload.so\","
            + "\"libs\":[{\"name\":\"libLLVM.so\",\"size\":64700000,\"sha256\":\""
            + "a".repeat(64)
            + "\"}]"
            + "}";

    private static final Optional<PvmCompilerManifest> PAYLOAD =
            PvmCompilerManifest.parse(PAYLOAD_JSON);

    @Test
    public void onlyReadyClaimsNonProtectedSupport() {
        for (AvfStatus status : AvfStatus.values()) {
            AcceleratorFacts facts = facts(status);

            if (status == AvfStatus.READY) {
                assertTrue(status.name(), facts.nonProtectedSupported());
                assertTrue(status.name(), facts.avfPresent());
                assertFalse(status.name(), facts.protectedOnly());
            } else {
                assertFalse(status.name(), facts.nonProtectedSupported());
            }
        }
    }

    @Test
    public void absentNonProtectedVmDoesNotProveTheProtectedMode() {
        AcceleratorFacts facts = facts(AvfStatus.MODE_UNSUPPORTED);
        assertTrue(facts.avfPresent());
        assertFalse(facts.protectedOnly());
        assertFalse(facts.nonProtectedSupported());
        assertFalse(facts.protectedVmSupported());
    }

    @Test
    public void onlyExplicitProtectedModeAndAuthorizationPermitThePayload() {
        for (VmSupport mode : VmSupport.values()) {
            for (PermissionState manage : PermissionState.values()) {
                var host = new AvfCapabilityEvaluator.AvfHostFacts.Builder(
                        35, List.of("arm64-v8a"), "true", true, manage, PermissionState.GRANTED)
                        .modeFacts(new AvfModeFacts(mode, VmSupport.UNSUPPORTED,
                                "unit", "unit", 0L, "unit")).build();
                var facts = new AndroidAcceleratorFactProvider(
                        () -> host, Optional::empty, () -> true,
                        () -> ThermalState.NOMINAL, () -> BatteryState.OK, () -> PAYLOAD).read();
                boolean authorized = mode == VmSupport.SUPPORTED && manage == PermissionState.GRANTED;
                assertEquals(authorized, facts.protectedVmSupported());
                assertEquals(authorized, facts.protectedOnly());
            }
        }
    }

    @Test
    public void standardProtectedBinaryDoesNotAuthorizeTheCustomVm() {
        for (VmSupport protectedMode : VmSupport.values()) {
            for (VmSupport nonProtected : List.of(VmSupport.SUPPORTED, VmSupport.UNSUPPORTED)) {
                for (PermissionState manage : PermissionState.values()) {
                    for (PermissionState custom : PermissionState.values()) {
                        var access = nonProtected == VmSupport.SUPPORTED
                                ? AvfPlatformFacts.AccessState.AVAILABLE
                                : AvfPlatformFacts.AccessState.MODE_UNSUPPORTED;
                        var facts = observed(access, manage, custom, protectedMode, nonProtected);
                        boolean allowed = protectedMode == VmSupport.SUPPORTED
                                && manage == PermissionState.GRANTED;
                        assertEquals(allowed, facts.protectedVmSupported());
                        assertEquals(allowed && nonProtected == VmSupport.UNSUPPORTED, facts.protectedOnly());
                        assertEquals(nonProtected == VmSupport.SUPPORTED
                                && manage == PermissionState.GRANTED && custom == PermissionState.GRANTED,
                                facts.nonProtectedSupported());
                    }
                }
            }
        }
    }

    @Test
    public void platformDenialWinsEvenIfCapabilityAndPermissionAreReported() {
        for (var access : AvfPlatformFacts.AccessState.values()) {
            if (access == AvfPlatformFacts.AccessState.AVAILABLE
                    || access == AvfPlatformFacts.AccessState.MODE_UNSUPPORTED) continue;
            var facts = observed(access, PermissionState.GRANTED, PermissionState.GRANTED,
                    VmSupport.SUPPORTED, VmSupport.SUPPORTED);
            assertFalse(access.name(), facts.protectedVmSupported());
            assertFalse(access.name(), facts.nonProtectedSupported());
        }
    }

    private static AcceleratorFacts observed(AvfPlatformFacts.AccessState access,
            PermissionState manage, PermissionState custom, VmSupport protectedMode, VmSupport nonProtected) {
        var modes = new AvfModeFacts(protectedMode, nonProtected, "unit", "unit", 0L, "unit");
        var platform = new AvfPlatformFacts(access, AvfPlatformFacts.ExemptionState.NOT_ATTEMPTED,
                manage, custom, modes, true);
        var host = new AvfCapabilityEvaluator.AvfHostFacts.Builder(
                35, List.of("arm64-v8a"), "true", true, manage, custom)
                .platformFacts(platform).build();
        return new AndroidAcceleratorFactProvider(() -> host, Optional::empty, () -> true,
                () -> ThermalState.NOMINAL, () -> BatteryState.OK, () -> PAYLOAD).read();
    }

    @Test
    public void payloadCompilerFactsStayConservativeUntilAManifestReaderExists() {
        for (AvfStatus status : AvfStatus.values()) {
            AcceleratorFacts facts = facts(status);

            assertFalse(status.name(), facts.payloadCompilerPresent());
            assertEquals(status.name(), "", facts.payloadCompilerVersion());
            assertEquals(status.name(), "", facts.payloadTargetTriple());
        }
    }

    @Test
    public void authorizationAndHiddenApiStatesClaimPresenceButNotSupport() {
        for (AvfStatus status : List.of(
                AvfStatus.NEEDS_AUTHORIZATION, AvfStatus.HIDDEN_API_BLOCKED)) {
            AcceleratorFacts facts = facts(status);

            assertTrue(status.name(), facts.avfPresent());
            assertFalse(status.name(), facts.nonProtectedSupported());
            assertFalse(status.name(), facts.protectedOnly());
        }
    }

    @Test
    public void unknownStatesClaimNothing() {
        for (AvfStatus status : List.of(
                AvfStatus.UNSUPPORTED, AvfStatus.REFLECTION_UNAVAILABLE, AvfStatus.MODE_UNKNOWN)) {
            AcceleratorFacts facts = facts(status);

            assertFalse(status.name(), facts.avfPresent());
            assertFalse(status.name(), facts.nonProtectedSupported());
        }
    }

    @Test
    public void missingVerdictClaimsNothing() {
        AcceleratorFacts facts = AndroidAcceleratorFactProvider.fromStatus(
                null, IMAGE, true, ThermalState.NOMINAL, BatteryState.OK);

        assertFalse(facts.avfPresent());
        assertFalse(facts.nonProtectedSupported());
    }

    @Test
    public void manifestSuppliesPresenceAndCompilerTriple() {
        AcceleratorFacts present = facts(AvfStatus.READY);

        assertTrue(present.acceleratorImagePresent());
        assertEquals("aarch64-linux-gnu", present.compilerTriple());

        AcceleratorFacts absent = AndroidAcceleratorFactProvider.fromStatus(
                AvfStatus.READY, Optional.empty(), true,
                ThermalState.NOMINAL, BatteryState.OK);

        assertFalse(absent.acceleratorImagePresent());
        assertEquals("", absent.compilerTriple());
    }

    @Test
    public void vsockAndBudgetsPassThrough() {
        AcceleratorFacts facts = AndroidAcceleratorFactProvider.fromStatus(
                AvfStatus.READY, IMAGE, false, ThermalState.MODERATE, BatteryState.LOW);

        assertFalse(facts.vsockSupported());
        assertEquals(ThermalState.MODERATE, facts.thermalState());
        assertEquals(BatteryState.LOW, facts.batteryState());
    }

    @Test
    public void thermalStatusMappingCoversPlatformCodes() {
        assertEquals(ThermalState.NOMINAL,
                AndroidAcceleratorFactProvider.mapThermalStatus(PowerManager.THERMAL_STATUS_NONE));
        assertEquals(ThermalState.LIGHT,
                AndroidAcceleratorFactProvider.mapThermalStatus(PowerManager.THERMAL_STATUS_LIGHT));
        assertEquals(ThermalState.MODERATE,
                AndroidAcceleratorFactProvider.mapThermalStatus(PowerManager.THERMAL_STATUS_MODERATE));
        assertEquals(ThermalState.SEVERE,
                AndroidAcceleratorFactProvider.mapThermalStatus(PowerManager.THERMAL_STATUS_SEVERE));
        assertEquals(ThermalState.CRITICAL,
                AndroidAcceleratorFactProvider.mapThermalStatus(PowerManager.THERMAL_STATUS_CRITICAL));
        assertEquals(ThermalState.UNKNOWN, AndroidAcceleratorFactProvider.mapThermalStatus(99));
    }

    @Test
    public void batteryMappingChargingAlwaysAllowsAndLowCapacityRefuses() {
        assertEquals(BatteryState.CHARGING, AndroidAcceleratorFactProvider.mapBattery(true, 3));
        assertEquals(BatteryState.OK, AndroidAcceleratorFactProvider.mapBattery(false, 100));
        assertEquals(BatteryState.OK,
                AndroidAcceleratorFactProvider.mapBattery(
                        false, AndroidAcceleratorFactProvider.BATTERY_OK_PERCENT));
        assertEquals(BatteryState.LOW,
                AndroidAcceleratorFactProvider.mapBattery(
                        false, AndroidAcceleratorFactProvider.BATTERY_OK_PERCENT - 1));
        assertEquals(BatteryState.CRITICAL,
                AndroidAcceleratorFactProvider.mapBattery(
                        false, AndroidAcceleratorFactProvider.BATTERY_CRITICAL_PERCENT - 1));
        assertEquals(BatteryState.UNKNOWN, AndroidAcceleratorFactProvider.mapBattery(false, -1));
    }

    @Test
    public void everyFailingSourceCollapsesToConservativeFacts() {
        AndroidAcceleratorFactProvider provider = new AndroidAcceleratorFactProvider(
                () -> {
                    throw new IllegalStateException("avf read failed");
                },
                () -> {
                    throw new IllegalStateException("manifest read failed");
                },
                () -> {
                    throw new IllegalStateException("vsock read failed");
                },
                () -> {
                    throw new IllegalStateException("thermal read failed");
                },
                () -> {
                    throw new IllegalStateException("battery read failed");
                });

        AcceleratorFacts facts = provider.read();

        assertFalse(facts.avfPresent());
        assertFalse(facts.nonProtectedSupported());
        assertFalse(facts.protectedOnly());
        assertFalse(facts.protectedVmSupported());
        assertFalse(facts.acceleratorImagePresent());
        assertFalse(facts.vsockSupported());
        assertFalse(facts.payloadCompilerPresent());
        assertEquals("", facts.compilerTriple());
        assertEquals("", facts.payloadCompilerVersion());
        assertEquals("", facts.payloadTargetTriple());
        assertEquals(ThermalState.UNKNOWN, facts.thermalState());
        assertEquals(BatteryState.UNKNOWN, facts.batteryState());
    }

    @Test
    public void nullSourcesCollapseToUnknownFacts() {
        AndroidAcceleratorFactProvider provider = new AndroidAcceleratorFactProvider(
                () -> null, () -> null, () -> false, () -> null, () -> null);

        AcceleratorFacts facts = provider.read();

        assertFalse(facts.avfPresent());
        assertFalse(facts.acceleratorImagePresent());
        assertEquals(ThermalState.UNKNOWN, facts.thermalState());
        assertEquals(BatteryState.UNKNOWN, facts.batteryState());
    }

    /** The real evaluator verdict, not a hand-built status, drives the mapping. */
    @Test
    public void realEvaluatorReadyVerdictYieldsNonProtectedSupport() {
        AvfCapabilityEvaluator.AvfReadiness readiness = AvfCapabilityEvaluator.evaluate(
                new AvfCapabilityEvaluator.AvfHostFacts.Builder(
                        33, List.of("arm64-v8a"), "true", true,
                        PermissionState.GRANTED, PermissionState.GRANTED)
                        .build());

        assertEquals(AvfStatus.READY, readiness.status());
        AcceleratorFacts facts = AndroidAcceleratorFactProvider.fromReadiness(
                readiness, IMAGE, true, ThermalState.NOMINAL, BatteryState.OK);

        assertTrue(facts.avfPresent());
        assertTrue(facts.nonProtectedSupported());
        assertFalse(facts.protectedOnly());
    }

    @Test
    public void realEvaluatorMissingPermissionRefusesTheLane() {
        AvfCapabilityEvaluator.AvfReadiness readiness = AvfCapabilityEvaluator.evaluate(
                new AvfCapabilityEvaluator.AvfHostFacts.Builder(
                        33, List.of("arm64-v8a"), "true", true,
                        PermissionState.DENIED, PermissionState.DENIED)
                        .build());

        assertEquals(AvfStatus.NEEDS_AUTHORIZATION, readiness.status());
        AcceleratorFacts facts = AndroidAcceleratorFactProvider.fromReadiness(
                readiness, IMAGE, true, ThermalState.NOMINAL, BatteryState.OK);

        assertTrue(facts.avfPresent());
        assertFalse(facts.nonProtectedSupported());
    }

    // PVM-09: the payload compiler facts come from the payload manifest only.

    @Test
    public void payloadFixtureParses() {
        assertTrue(PAYLOAD.isPresent());
        assertEquals("22.1.8", PAYLOAD.orElseThrow().compilerVersion());
    }

    @Test
    public void payloadManifestSuppliesPresenceVersionAndTriple() {
        AcceleratorFacts facts = AndroidAcceleratorFactProvider.fromStatus(
                AvfStatus.MODE_UNSUPPORTED, IMAGE, true,
                ThermalState.NOMINAL, BatteryState.OK, PAYLOAD);

        assertTrue(facts.payloadCompilerPresent());
        assertEquals("22.1.8", facts.payloadCompilerVersion());
        assertEquals("aarch64-unknown-linux-android", facts.payloadTargetTriple());
    }

    @Test
    public void absentPayloadManifestClaimsNoCompiler() {
        AcceleratorFacts missing = AndroidAcceleratorFactProvider.fromStatus(
                AvfStatus.MODE_UNSUPPORTED, IMAGE, true,
                ThermalState.NOMINAL, BatteryState.OK, Optional.empty());
        AcceleratorFacts nullManifest = AndroidAcceleratorFactProvider.fromStatus(
                AvfStatus.MODE_UNSUPPORTED, IMAGE, true,
                ThermalState.NOMINAL, BatteryState.OK, null);

        assertFalse(missing.payloadCompilerPresent());
        assertEquals("", missing.payloadCompilerVersion());
        assertEquals("", missing.payloadTargetTriple());
        assertFalse(nullManifest.payloadCompilerPresent());
        assertEquals("", nullManifest.payloadCompilerVersion());
        assertEquals("", nullManifest.payloadTargetTriple());
    }

    @Test
    public void malformedOrIncompletePayloadManifestClaimsNoCompiler() {
        for (String broken : List.of(
                "{",
                "not json",
                "[]",
                PAYLOAD_JSON.replace("\"compiler_version\":\"22.1.8\",", ""),
                PAYLOAD_JSON.replace("\"22.1.8\"", "\"   \""),
                PAYLOAD_JSON.replace("\"aarch64-unknown-linux-android\"", "\" \""))) {
            AcceleratorFacts facts = AndroidAcceleratorFactProvider.fromStatus(
                    AvfStatus.MODE_UNSUPPORTED, IMAGE, true,
                    ThermalState.NOMINAL, BatteryState.OK, PvmCompilerManifest.parse(broken));

            assertFalse(broken, facts.payloadCompilerPresent());
            assertEquals(broken, "", facts.payloadCompilerVersion());
            assertEquals(broken, "", facts.payloadTargetTriple());
        }
    }

    @Test
    public void payloadFactsDoNotDecideProtectedVmSupport() {
        AcceleratorFacts ready = AndroidAcceleratorFactProvider.fromStatus(
                AvfStatus.READY, IMAGE, true, ThermalState.NOMINAL, BatteryState.OK, PAYLOAD);
        AcceleratorFacts protectedOnly = AndroidAcceleratorFactProvider.fromStatus(
                AvfStatus.MODE_UNSUPPORTED, IMAGE, true,
                ThermalState.NOMINAL, BatteryState.OK, PAYLOAD);

        assertFalse(ready.protectedVmSupported());
        assertFalse(protectedOnly.protectedVmSupported());
    }

    @Test
    public void providerReadsThePayloadManifestSeam() {
        AndroidAcceleratorFactProvider provider = new AndroidAcceleratorFactProvider(
                AndroidAcceleratorFactProviderTest::protectedOnlyHostFacts,
                Optional::empty,
                () -> true,
                () -> ThermalState.NOMINAL,
                () -> BatteryState.OK,
                () -> PAYLOAD);

        AcceleratorFacts facts = provider.read();

        assertTrue(facts.payloadCompilerPresent());
        assertEquals("22.1.8", facts.payloadCompilerVersion());
        assertEquals("aarch64-unknown-linux-android", facts.payloadTargetTriple());
        assertTrue(facts.protectedVmSupported());
    }

    @Test
    public void failingPayloadSourceCollapsesToConservativeFacts() {
        AndroidAcceleratorFactProvider provider = new AndroidAcceleratorFactProvider(
                AndroidAcceleratorFactProviderTest::protectedOnlyHostFacts,
                Optional::empty,
                () -> true,
                () -> ThermalState.NOMINAL,
                () -> BatteryState.OK,
                () -> {
                    throw new IllegalStateException("payload manifest read failed");
                });

        AcceleratorFacts facts = provider.read();

        assertFalse(facts.payloadCompilerPresent());
        assertEquals("", facts.payloadCompilerVersion());
        assertEquals("", facts.payloadTargetTriple());
    }

    /** A platform that answers "protected VMs only", as the payload lane needs. */
    private static AvfCapabilityEvaluator.AvfHostFacts protectedOnlyHostFacts() {
        return new AvfCapabilityEvaluator.AvfHostFacts.Builder(
                33, List.of("arm64-v8a"), "true", true,
                PermissionState.GRANTED, PermissionState.GRANTED)
                .modeFacts(new AvfModeFacts(
                        VmSupport.SUPPORTED, VmSupport.UNSUPPORTED,
                        "unit-test", "unit-test", 0L, "unit-test"))
                .build();
    }

    private static AcceleratorFacts facts(AvfStatus status) {
        return AndroidAcceleratorFactProvider.fromStatus(
                status, IMAGE, true, ThermalState.NOMINAL, BatteryState.OK);
    }
}
