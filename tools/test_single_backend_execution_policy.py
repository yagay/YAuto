"""Guard YAuto automatic action routes against concurrent redundant backends.

Observation events may need OEM fallbacks; actions run one backend at a time.
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
def read(path):
    return (ROOT / path).read_text(encoding="utf-8")

class SingleBackendExecutionPolicyTest(unittest.TestCase):
    def test_capability_broker_sequential(self):
        s = read("core/capability/src/main/kotlin/com/yagay/yauto/core/capability/Capability.kt")
        self.assertIn('CapabilityBackendPriority.rank(it.id, privilegedFirst)', s)
        self.assertIn('if (!available) continue', s)
        self.assertIn('!CapabilityFallbackPolicy.canRetryAfterFailure(request, result)', s)
        self.assertIn('for (backend in supported)', s)

    def test_legacy_auto_tries_privilege_first_and_stops_after_success(self):
        s = read("core/registry/src/main/kotlin/com/yagay/yauto/core/registry/FeatureMethodRouting.kt")
        self.assertIn('val privileged = shortx()', s)
        self.assertIn('if (succeeded(privileged) || !macroSupported || !canSafelyRetry(privileged)) privileged else macrodroid()', s)
        self.assertIn('FeatureMethod.NO_ROOT -> if (macroSupported) macrodroid() else null', s)

    def test_manual_backend_is_pinned(self):
        s = read("core/registry/src/main/kotlin/com/yagay/yauto/core/registry/FeatureMethodRouting.kt")
        self.assertIn('val choices = preferred?.let { listOf(it) } ?: candidates', s)
        self.assertIn('if (succeeded(result) || !canSafelyRetry(result)) return result', s)

    def test_global_action_routes_follow_priority(self):
        s = read("platform/android/src/main/kotlin/com/yagay/yauto/platform/android/AndroidLsposedFeaturePack.kt")
        self.assertIn('listOf("lsposed", "root")', s)
        self.assertIn('listOf("accessibility", "shizuku")', s)
        a = read("platform/accessibility/src/main/kotlin/com/yagay/yauto/platform/accessibility/AccessibilityFeaturePack.kt")
        self.assertIn('listOf("lsposed", "root")', a)
        self.assertIn('listOf("accessibility", "shizuku")', a)

    def test_google_circle_search_has_native_lsposed_route(self):
        pack = read("feature/standard/src/main/kotlin/com/yagay/yauto/feature/standard/SystemFeaturePack.kt")
        self.assertIn("operation == SystemOperations.GOOGLE_CIRCLE_SEARCH) CapabilityIds.LSPOSED", pack)
        backend = read("platform/xposed/src/main/kotlin/com/yagay/yauto/platform/xposed/XposedBackend.kt")
        self.assertRegex(backend, r"(?s)request\.capability == CapabilityIds\.LSPOSED &&\s*request\.operationId in setOf\(\s*SystemBridgeProtocol\.GOOGLE_CIRCLE_SEARCH,")
        self.assertIn("request.capability == CapabilityIds.LSPOSED -> requestSystem(request.operationId, request.payload)", backend)
        registration = read("platform/xposed/src/main/kotlin/com/yagay/yauto/platform/xposed/XposedSystemBridgeRegistration.kt")
        self.assertRegex(registration, r"(?s)SystemBridgeProtocol\.GOOGLE_CIRCLE_SEARCH -> \{[^}]*startGoogleCircleSearch\(classLoader\)")
        self.assertIn('"showSessionFromSession"', registration)
        self.assertIn('check(result == true)', registration)

    def test_circle_search_does_not_queue_a_probe_before_the_action(self):
        broker = read("core/capability/src/main/kotlin/com/yagay/yauto/core/capability/Capability.kt")
        self.assertIn("backend.canAttempt(request, environment)", broker)
        backend = read("platform/xposed/src/main/kotlin/com/yagay/yauto/platform/xposed/XposedBackend.kt")
        self.assertRegex(backend, r"(?s)override suspend fun canAttempt\(.*?if \(request.operationId == SystemOperations.GOOGLE_CIRCLE_SEARCH.*?\) true\s*else isAvailable\(environment\)")
        self.assertIn("intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)", backend)
        self.assertIn("SystemBridgeProtocol.CTS_DISPATCH_ELAPSED_MS", backend)
        self.assertIn("val roundTripMs = SystemClock.elapsedRealtime() - dispatchElapsedMs", backend)
        registration = read("platform/xposed/src/main/kotlin/com/yagay/yauto/platform/xposed/XposedSystemBridgeRegistration.kt")
        self.assertIn("response.putLong(SystemBridgeProtocol.CTS_QUEUE_MS, queueMs)", registration)
        self.assertIn("response.putLong(SystemBridgeProtocol.CTS_NATIVE_MS, nativeMs)", registration)
        pack = read("feature/standard/src/main/kotlin/com/yagay/yauto/feature/standard/SystemFeaturePack.kt")
        self.assertIn("allowFallback = operation != SystemOperations.GOOGLE_CIRCLE_SEARCH", pack)

    def test_health_scanner_reports_one_alternative_not_all_permissions(self):
        s = read("app/src/main/kotlin/com/yagay/yauto/FeatureHealthScanner.kt")
        self.assertIn('val nextOption = options.minWithOrNull(', s)
        self.assertIn('nextOption?.requirements?.filterNot(available).orEmpty().toSet()', s)
        self.assertNotIn('options.flatMap { it.requirements }.filterNot(available).toSet()', s)

    def test_idle_hardware_rules_do_not_forward_accessibility_keys(self):
        s = read("app/src/main/kotlin/com/yagay/yauto/AutomationRuntimeService.kt")
        self.assertIn('if (!hardwareKeyAutomationEnabled) return@setKeyListener', s)
        self.assertIn('hardwareKeyArbiter?.accept(event)', s)

if __name__ == "__main__":
    unittest.main()
