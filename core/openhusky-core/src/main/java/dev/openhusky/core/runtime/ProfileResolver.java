package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.context.ToolPairSanitizer;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Package-private resolution helper for {@link AgentProfile} precedence rules (RFC-025 §4.3).
 */
final class ProfileResolver {

    private static final Logger LOG = LoggerFactory.getLogger(ProfileResolver.class);

    private ProfileResolver() {}

    static String resolveActiveProfileId(AgentRuntime runtime, SessionEntry.ProfileChangeEntry entry) {
        if (runtime.profiles().isEmpty()) {
            return null;
        }
        if (entry == null) {
            return runtime.defaultProfileId();
        }
        String persistedId = entry.profileId();
        if (persistedId == null) {
            return null;
        }
        if (runtime.profiles().containsKey(persistedId)) {
            return persistedId;
        }
        String fallback = runtime.defaultProfileId();
        LOG.warn("Persisted active profile '{}' is no longer registered on AgentRuntime; falling back to '{}'",
                persistedId, fallback);
        return fallback;
    }

    static AgentProfile resolveActiveProfile(AgentRuntime runtime, String activeProfileId) {
        if (activeProfileId == null || runtime.profiles().isEmpty()) {
            return null;
        }
        AgentProfile profile = runtime.profile(activeProfileId).orElse(null);
        if (profile != null) {
            return profile;
        }
        String fallback = runtime.defaultProfileId();
        LOG.warn("Active profile '{}' is not registered on AgentRuntime; falling back to '{}'",
                activeProfileId, fallback);
        return fallback != null ? runtime.profile(fallback).orElse(null) : null;
    }

    static String resolveSystemPrompt(AgentRuntime runtime,
                                      AgentProfile activeProfile,
                                      EffectiveRunConfig runConfig,
                                      AgentRuntime.SessionContext sessionCtx) {
        if (activeProfile != null) {
            if (activeProfile.systemPromptSupplier() != null) {
                String supplied = activeProfile.systemPromptSupplier().apply(sessionCtx);
                return supplied != null ? supplied : "";
            }
            if (activeProfile.systemPrompt() != null) {
                return activeProfile.systemPrompt();
            }
        }
        return runConfig.resolveSystemPrompt(runtime, sessionCtx);
    }

    static Supplier<AgentSession.PolicyState> resolvePolicyStateSupplier(AgentProfile activeProfile,
                                                                       EffectiveRunConfig runConfig) {
        if (activeProfile == null) {
            return runConfig.policyStateSupplier();
        }
        PermissionPolicy profilePolicy = activeProfile.permissionPolicy();
        PermissionPolicy runOverride = runConfig.runOptionsPermissionPolicy();
        if (profilePolicy == null && runOverride == null) {
            return runConfig.policyStateSupplier();
        }
        Supplier<AgentSession.PolicyState> sessionSupplier = runConfig.sessionPolicyStateSupplier();
        return () -> {
            AgentSession.PolicyState sessionState = sessionSupplier.get();
            PermissionPolicy base = profilePolicy != null ? profilePolicy : sessionState.policy();
            PermissionPolicy effective = runOverride != null
                    ? PermissionPolicy.strictest(base, runOverride)
                    : base;
            boolean perRunOverride = runOverride != null;
            return new AgentSession.PolicyState(sessionState.generation(), effective, perRunOverride);
        };
    }

    static AgentSession.ModelBinding resolveModelBinding(AgentRuntime runtime,
                                                         AgentProfile activeProfile,
                                                         EffectiveRunConfig runConfig,
                                                         Principal principal,
                                                         AgentSession.ModelBinding sessionBinding) {
        ModelSpec optsModel = runConfig.runOptionsModel();
        LlmClient optsClient = runConfig.runOptionsLlmClient();
        ReasoningEffort optsEffort = runConfig.runOptionsReasoningEffort();
        if (activeProfile == null) {
            ModelSpec m = optsModel != null ? optsModel : sessionBinding.model();
            LlmClient c = optsClient != null ? optsClient : sessionBinding.client();
            ReasoningEffort e = optsEffort != null ? optsEffort : sessionBinding.reasoningEffort();
            if (m == null || c == null) {
                throw new IllegalStateException(
                        "Both LlmClient and ModelSpec must remain non-null during run execution");
            }
            return new AgentSession.ModelBinding(m, c, e);
        }

        ReasoningEffort effectiveEffort = optsEffort != null
                ? optsEffort
                : (activeProfile.reasoningEffort() != null
                        ? activeProfile.reasoningEffort()
                        : sessionBinding.reasoningEffort());

        ModelSpec profModel = activeProfile.modelSpec();
        LlmClient profClient = activeProfile.llmClient();

        ModelSpec effectiveModel;
        LlmClient effectiveClient;

        if (optsClient != null && optsModel != null) {
            // BYOK LlmClient is NEVER bypassed; profile may select a specialist tier on same provider & protocol.
            effectiveClient = optsClient;
            effectiveModel = (profModel != null && sameProviderAndProtocol(profModel, optsModel))
                    ? profModel
                    : optsModel;
        } else if (optsClient != null) {
            effectiveClient = optsClient;
            if (profModel != null
                    && (sessionBinding.model() == null || sameProviderAndProtocol(profModel, sessionBinding.model()))) {
                effectiveModel = profModel;
            } else {
                effectiveModel = sessionBinding.model();
            }
        } else if (optsModel != null) {
            if (profModel != null && sameProviderAndProtocol(profModel, optsModel)) {
                effectiveModel = profModel;
            } else {
                effectiveModel = optsModel;
            }
            if (effectiveModel == profModel && profClient != null) {
                effectiveClient = profClient;
            } else if (sessionBinding.client() != null
                    && (sessionBinding.model() == null || sameProviderAndProtocol(effectiveModel, sessionBinding.model()))) {
                effectiveClient = sessionBinding.client();
            } else {
                effectiveClient = resolveClientViaResolver(
                        runtime, activeProfile.id(), effectiveModel, effectiveEffort, principal);
            }
        } else if (profModel != null) {
            effectiveModel = profModel;
            if (profClient != null) {
                effectiveClient = profClient;
            } else if (sessionBinding.client() != null
                    && sessionBinding.model() != null
                    && sameProviderAndProtocol(profModel, sessionBinding.model())) {
                effectiveClient = sessionBinding.client();
            } else {
                effectiveClient = resolveClientViaResolver(
                        runtime, activeProfile.id(), profModel, effectiveEffort, principal);
            }
        } else {
            effectiveModel = sessionBinding.model();
            effectiveClient = profClient != null ? profClient : sessionBinding.client();
        }

        if (effectiveModel == null || effectiveClient == null) {
            throw new IllegalStateException(
                    "Both LlmClient and ModelSpec must remain non-null during run execution for profile '"
                            + activeProfile.id() + "'");
        }
        return new AgentSession.ModelBinding(effectiveModel, effectiveClient, effectiveEffort);
    }

    static List<Message> applyHistoryFilter(AgentProfile activeProfile, List<Message> sanitizedMessages) {
        if (activeProfile == null || activeProfile.historyFilter() == null) {
            return sanitizedMessages;
        }
        List<Message> filtered = activeProfile.historyFilter().apply(sanitizedMessages);
        if (filtered == null) {
            throw new IllegalStateException(
                    "AgentProfile '" + activeProfile.id() + "' historyFilter returned null");
        }
        return ToolPairSanitizer.sanitize(filtered);
    }

    private static boolean sameProviderAndProtocol(ModelSpec a, ModelSpec b) {
        return a != null && b != null
                && Objects.equals(a.provider(), b.provider())
                && a.protocol() == b.protocol();
    }

    private static LlmClient resolveClientViaResolver(AgentRuntime runtime,
                                                      String profileId,
                                                      ModelSpec targetModel,
                                                      ReasoningEffort effort,
                                                      Principal principal) {
        if (runtime.modelBindingResolver() != null) {
            Optional<AgentSession.ModelBinding> resolved = runtime.modelBindingResolver().resolve(
                    targetModel.provider(), targetModel.id(), effort, principal);
            if (resolved != null && resolved.isPresent() && resolved.get().client() != null) {
                return resolved.get().client();
            }
        }
        throw new IllegalStateException(
                "Profile '" + profileId + "' specifies model '" + targetModel.id()
                        + "' (" + targetModel.provider() + "/" + targetModel.protocol()
                        + ") without a compatible LlmClient; configure .model(spec, client) or runtime.modelBindingResolver(...)");
    }
}
