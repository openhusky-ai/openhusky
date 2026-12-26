package dev.openhusky.core.policy;

import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.DENY;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.REQUIRE_APPROVAL;
import static org.junit.jupiter.api.Assertions.*;

class ToolArgumentPolicyTest {

    private static AgentTool tool(String name, boolean readOnly) {
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec(name, "test tool",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }

            @Override
            public boolean readOnly() {
                return readOnly;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("ok");
            }
        };
    }

    private static ToolArgumentRequest req(String toolName, Map<String, Object> args) {
        return new ToolArgumentRequest(toolName, args, Principal.of("u1", "t1"), "s1", "r1", null, false, Map.of());
    }

    @Test
    void refundAmountBoundariesAndRequireLongExactIntegers() {
        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", "refund-v1", request -> {
                    long cents = request.requireLong("amountInCents");
                    if (cents <= 0 || cents > 1_000_000L) {
                        return DENY;
                    }
                    return cents > 10_000L ? REQUIRE_APPROVAL : ALLOW;
                })
                .build();

        AgentTool refund = tool("refund", false);

        assertEquals(ALLOW, policy.evaluateWithArguments(refund, req("refund", Map.of("amountInCents", 1))).decision());
        assertEquals(ALLOW, policy.evaluateWithArguments(refund, req("refund", Map.of("amountInCents", 10_000))).decision());
        assertEquals(REQUIRE_APPROVAL, policy.evaluateWithArguments(refund, req("refund", Map.of("amountInCents", 10_001))).decision());
        assertEquals(REQUIRE_APPROVAL, policy.evaluateWithArguments(refund, req("refund", Map.of("amountInCents", 1_000_000L))).decision());
        assertEquals(DENY, policy.evaluateWithArguments(refund, req("refund", Map.of("amountInCents", 0))).decision());
        assertEquals(DENY, policy.evaluateWithArguments(refund, req("refund", Map.of("amountInCents", -50))).decision());
        assertEquals(DENY, policy.evaluateWithArguments(refund, req("refund", Map.of("amountInCents", 1_000_001L))).decision());
        assertEquals(ALLOW, policy.evaluateWithArguments(refund, req("refund", Map.of("amountInCents", BigInteger.valueOf(500)))).decision());

        // Missing, null, float, BigDecimal, string, boolean, overflow -> DENY with sanitized error
        Map<String, Object> nullMap = new LinkedHashMap<>();
        nullMap.put("amountInCents", null);
        List<Map<String, Object>> badInputs = List.of(
                Map.of(),
                nullMap,
                Map.of("amountInCents", 100.0d),
                Map.of("amountInCents", 100.5f),
                Map.of("amountInCents", new BigDecimal("100")),
                Map.of("amountInCents", "100"),
                Map.of("amountInCents", true),
                Map.of("amountInCents", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)),
                Map.of("amountInCents", BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE))
        );
        for (Map<String, Object> bad : badInputs) {
            PermissionPolicy.ArgumentEvaluation eval = policy.evaluateWithArguments(refund, req("refund", bad));
            assertEquals(DENY, eval.decision(), "Expected DENY for input: " + bad);
            assertTrue(eval.controlled());
            assertTrue(eval.policyError());
            assertEquals("refund-v1", eval.ruleId());
            assertFalse(eval.reason().contains("100.5"));
            assertFalse(eval.reason().contains("amountInCents"));
        }
    }

    @Test
    void principalProfileAndReadOnlyAndDeepFrozenStateAndNulls() {
        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", "ctx-v1", request -> {
                    assertThrows(UnsupportedOperationException.class, () -> request.arguments().put("x", 1));
                    assertThrows(UnsupportedOperationException.class, () -> ((Map<String, Object>) request.arguments().get("meta")).put("k", "v"));
                    assertThrows(UnsupportedOperationException.class, () -> ((List<Object>) request.arguments().get("items")).add("z"));
                    assertThrows(UnsupportedOperationException.class, () -> request.state().put("ns", Map.of()));
                    assertThrows(UnsupportedOperationException.class, () -> request.state().get("billing").put("tier", "vip"));
                    assertTrue(request.arguments().containsKey("note"));
                    assertNull(request.arguments().get("note"));
                    assertNull(((List<Object>) request.arguments().get("items")).get(1));
                    assertEquals("s-1", request.sessionId());
                    assertEquals("r-1", request.runId());
                    assertEquals("support", request.profileId());
                    assertFalse(request.readOnly());
                    if (!"admin".equals(request.principal().id())) {
                        return DENY;
                    }
                    Object tier = request.state().get("billing").get("tier");
                    return "vip".equals(tier) ? ALLOW : REQUIRE_APPROVAL;
                })
                .build();

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("a", 1);
        List<Object> items = new ArrayList<>();
        items.add("one");
        items.add(null);
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("note", null);
        args.put("meta", nested);
        args.put("items", items);

        Map<String, Object> billingState = new LinkedHashMap<>();
        billingState.put("tier", "vip");
        Map<String, Map<String, Object>> state = new LinkedHashMap<>();
        state.put("billing", billingState);

        AgentTool refund = tool("refund", false);
        assertEquals(DENY, policy.evaluateWithArguments(refund,
                new ToolArgumentRequest("refund", args, Principal.of("bob", "t1"), "s-1", "r-1", "support", false, state)).decision());

        // Mutating caller maps after request creation does not alter frozen request
        ToolArgumentRequest adminReq = new ToolArgumentRequest(
                "refund", args, Principal.of("admin", "t1"), "s-1", "r-1", "support", false, state);
        billingState.put("tier", "free");
        nested.put("a", 999);
        assertEquals(ALLOW, policy.evaluateWithArguments(refund, adminReq).decision());
    }

    @Test
    void rejectsInvalidPatternRuleIdNullPolicyAndDuplicateRuleId() {
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("", "r1", r -> ALLOW));
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("   ", "r1", r -> ALLOW));
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("foo*bar", "r1", r -> ALLOW));
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("*foo", "r1", r -> ALLOW));
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("foo**", "r1", r -> ALLOW));
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("refund", "", r -> ALLOW));
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("refund", "bad rule id", r -> ALLOW));
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("refund", "a".repeat(65), r -> ALLOW));
        assertThrows(NullPointerException.class, () ->
                PermissionPolicy.failClosed().argumentPolicy("refund", "r1", null));
        assertThrows(IllegalArgumentException.class, () ->
                PermissionPolicy.failClosed()
                        .argumentPolicy("refund", "dup-v1", r -> ALLOW)
                        .argumentPolicy("other", "dup-v1", r -> ALLOW));

        // Valid ruleId chars: ASCII letters, digits, ., _, -
        assertDoesNotThrow(() -> PermissionPolicy.failClosed()
                .argumentPolicy("*", "A_b-1.0", r -> ALLOW)
                .argumentPolicy("mcp:billing/*", "b".repeat(64), r -> ALLOW)
                .build());
    }

    @Test
    void baseDenyShortCircuitsAndAllowCannotAuthorizeUnauthorizedTool() {
        AtomicInteger calls = new AtomicInteger();
        PermissionPolicy denied = PermissionPolicy.failClosed()
                .deny("refund")
                .argumentPolicy("refund", "r1", r -> {
                    calls.incrementAndGet();
                    return ALLOW;
                })
                .build();
        PermissionPolicy.ArgumentEvaluation eval = denied.evaluateWithArguments(tool("refund", false), req("refund", Map.of()));
        assertEquals(DENY, eval.decision());
        assertEquals(0, calls.get());
        assertTrue(eval.controlled());

        PermissionPolicy unallowed = PermissionPolicy.failClosed()
                .argumentPolicy("refund", "r1", r -> ALLOW)
                .build();
        assertEquals(DENY, unallowed.evaluateWithArguments(tool("refund", false), req("refund", Map.of())).decision());
        assertEquals(0, calls.get());

        PermissionPolicy baseApproval = PermissionPolicy.failClosed()
                .requireApproval("refund")
                .argumentPolicy("refund", "r1", r -> ALLOW)
                .build();
        PermissionPolicy.ArgumentEvaluation approvalEval =
                baseApproval.evaluateWithArguments(tool("refund", false), req("refund", Map.of()));
        assertEquals(REQUIRE_APPROVAL, approvalEval.decision());
        assertTrue(approvalEval.controlled());
        assertTrue(approvalEval.reason().contains("one-time"));
    }

    @Test
    void multiRuleWildcardPrecedenceAndSameFingerprintStrictestEvaluatesBothSides() {
        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("billing:*")
                .argumentPolicy("*", "z-rule", r -> REQUIRE_APPROVAL)
                .argumentPolicy("billing:*", "a-rule", r -> REQUIRE_APPROVAL)
                .build();
        PermissionPolicy.ArgumentEvaluation tie =
                policy.evaluateWithArguments(tool("billing:refund", false), req("billing:refund", Map.of()));
        assertEquals(REQUIRE_APPROVAL, tie.decision());
        assertEquals("a-rule", tie.ruleId());

        // Same pattern + ruleId => identical fingerprint, but DIFFERENT lambdas!
        AtomicInteger leftCalls = new AtomicInteger();
        AtomicInteger rightCalls = new AtomicInteger();
        PermissionPolicy left = PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", "same-v1", r -> {
                    leftCalls.incrementAndGet();
                    return ALLOW;
                })
                .build();
        PermissionPolicy right = PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", "same-v1", r -> {
                    rightCalls.incrementAndGet();
                    return DENY;
                })
                .build();
        assertEquals(left.fingerprint(), right.fingerprint());

        PermissionPolicy composed = PermissionPolicy.strictest(left, right);
        assertNotSame(left, composed);
        PermissionPolicy.ArgumentEvaluation eval = composed.evaluateWithArguments(tool("refund", false), req("refund", Map.of()));
        assertEquals(DENY, eval.decision());
        assertEquals(1, leftCalls.get());
        assertEquals(1, rightCalls.get());

        // Same object instance may be deduplicated
        assertSame(left, PermissionPolicy.strictest(left, left));
    }

    @Test
    void deterministicFingerprintPreservedWithoutRulesAndChangesWithRules() {
        PermissionPolicy baseA = PermissionPolicy.failClosed().allow("a", "b").requireApproval("c").build();
        PermissionPolicy baseB = PermissionPolicy.failClosed().allow("b", "a").requireApproval("c").build();
        assertEquals(baseA.fingerprint(), baseB.fingerprint());

        // Verify byte-for-byte identical to pre-RFC-034 formula
        assertEquals(baseA.fingerprint(), PermissionPolicy.strictest(baseA, baseB).fingerprint());
        assertSame(baseA, PermissionPolicy.strictest(baseA, baseB));

        PermissionPolicy withRuleV1 = PermissionPolicy.failClosed()
                .allow("a", "b").requireApproval("c")
                .argumentPolicy("a", "v1", r -> ALLOW)
                .build();
        PermissionPolicy withRuleV1Again = PermissionPolicy.failClosed()
                .allow("b", "a").requireApproval("c")
                .argumentPolicy("a", "v1", r -> DENY)
                .build();
        PermissionPolicy withRuleV2 = PermissionPolicy.failClosed()
                .allow("a", "b").requireApproval("c")
                .argumentPolicy("a", "v2", r -> ALLOW)
                .build();
        PermissionPolicy withOtherPattern = PermissionPolicy.failClosed()
                .allow("a", "b").requireApproval("c")
                .argumentPolicy("b", "v1", r -> ALLOW)
                .build();

        assertNotEquals(baseA.fingerprint(), withRuleV1.fingerprint());
        assertEquals(withRuleV1.fingerprint(), withRuleV1Again.fingerprint());
        assertNotEquals(withRuleV1.fingerprint(), withRuleV2.fingerprint());
        assertNotEquals(withRuleV1.fingerprint(), withOtherPattern.fingerprint());
    }

    @Test
    void nullResultExceptionRedactionAndCancellationPreserved() {
        PermissionPolicy nullRule = PermissionPolicy.failClosed()
                .allow("t")
                .argumentPolicy("t", "null-v1", r -> null)
                .build();
        PermissionPolicy.ArgumentEvaluation nullEval = nullRule.evaluateWithArguments(tool("t", false), req("t", Map.of()));
        assertEquals(DENY, nullEval.decision());
        assertTrue(nullEval.policyError());
        assertEquals("null-v1", nullEval.ruleId());

        PermissionPolicy boom = PermissionPolicy.failClosed()
                .allow("t")
                .argumentPolicy("t", "boom-v1", r -> {
                    throw new IllegalStateException("SECRET_TOKEN=xyz amount=999");
                })
                .build();
        PermissionPolicy.ArgumentEvaluation boomEval = boom.evaluateWithArguments(tool("t", false), req("t", Map.of()));
        assertEquals(DENY, boomEval.decision());
        assertTrue(boomEval.policyError());
        assertFalse(boomEval.reason().contains("SECRET_TOKEN"));
        assertFalse(boomEval.reason().contains("999"));

        PermissionPolicy cancel = PermissionPolicy.failClosed()
                .allow("t")
                .argumentPolicy("t", "cancel-v1", r -> {
                    throw new AbortSignal.AbortedException("user cancelled");
                })
                .build();
        assertThrows(AbortSignal.AbortedException.class, () ->
                cancel.evaluateWithArguments(tool("t", false), req("t", Map.of())));

        // Interruption flag must not be cleared
        PermissionPolicy interrupt = PermissionPolicy.failClosed()
                .allow("t")
                .argumentPolicy("t", "int-v1", r -> {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("interrupted");
                })
                .build();
        try {
            assertEquals(DENY, interrupt.evaluateWithArguments(tool("t", false), req("t", Map.of())).decision());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void nameLevelEvaluateDoesNotInvokeArgumentPolicy() {
        AtomicInteger calls = new AtomicInteger();
        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", "r1", r -> {
                    calls.incrementAndGet();
                    return DENY;
                })
                .build();
        assertEquals(ALLOW, policy.evaluate(tool("refund", false)));
        assertEquals(ALLOW, policy.evaluate("refund"));
        assertEquals(ALLOW, policy.evaluateExplicitRule("refund").orElseThrow());
        assertTrue(policy.matchesArgumentPolicy("refund"));
        assertFalse(policy.matchesArgumentPolicy("other"));
        assertEquals(0, calls.get());
    }
}
