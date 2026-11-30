package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Isolated Core integration under development. NOT a Bukkit service or production login.
 * VK pending changes, bans, the shared game throttle, session issuance and publication
 * are not atomically serialized with this class. Never expose it to real web traffic.
 */
final class ExperimentalCoreWebSecurity {
    private final RegistrationStore store;
    private final AuthThrottle throttle;
    private final ExperimentalWebAttemptJournal attempts;
    private final VkSecondFactor vk;
    private final Supplier<PluginConfig> config;
    private final Predicate<String> vkChangePending;
    private final Predicate<RegistrationStore.WebVerifiedIdentity> externalAllowed;
    private final LongSupplier clock;
    private final Set<String> active=new HashSet<>();
    private static final int MAX_ACTIVE=2;

    static final class Proof {
        private final ExperimentalCoreWebSecurity owner;
        private final RegistrationStore.WebCredentialProof core;
        private boolean consumed;
        private final VkSecondFactor.ExperimentalWebClear vk;
        private final String name, peer;
        private final PluginConfig config;
        private Proof(ExperimentalCoreWebSecurity owner,RegistrationStore.WebCredentialProof core,VkSecondFactor.ExperimentalWebClear vk,String name,String peer,PluginConfig config) {
            this.owner=owner; this.core=core; this.vk=vk; this.name=name; this.peer=peer; this.config=config;
        }
        @Override public String toString() { return "CoreWebProof[redacted]"; }
    }
    static final class Verified {
        private final ExperimentalCoreWebSecurity owner;
        private final RegistrationStore.WebVerifiedIdentity identity;
        private final VkSecondFactor.ExperimentalWebClear vk;
        private final PluginConfig config;
        private Verified(ExperimentalCoreWebSecurity owner,RegistrationStore.WebVerifiedIdentity identity,VkSecondFactor.ExperimentalWebClear vk,PluginConfig config) {
            this.owner=owner; this.identity=identity; this.vk=vk; this.config=config;
        }
        RegistrationStore.WebVerifiedIdentity identity() { return identity; }
        @Override public String toString() { return "CoreWebVerified[redacted]"; }
    }
    ExperimentalCoreWebSecurity(RegistrationStore store, AuthThrottle throttle, ExperimentalWebAttemptJournal attempts, VkSecondFactor vk,
                                Supplier<PluginConfig> config, Predicate<String> vkChangePending,
                                Predicate<RegistrationStore.WebVerifiedIdentity> externalAllowed, LongSupplier clock) {
        this.store=Objects.requireNonNull(store); this.throttle=Objects.requireNonNull(throttle);
        this.attempts=Objects.requireNonNull(attempts); this.vk=Objects.requireNonNull(vk);
        this.config=Objects.requireNonNull(config); this.vkChangePending=Objects.requireNonNull(vkChangePending);
        this.externalAllowed=Objects.requireNonNull(externalAllowed); this.clock=Objects.requireNonNull(clock);
    }
    /** Peer must be authenticated by the transport; forwarded headers are not evidence. */
    Proof prepare(String name,String password,String totp,InetAddress peer) {
        if (name==null || !name.matches("[A-Za-z0-9_]{1,16}") || peer==null) return null;
        String key=name.toLowerCase(Locale.ROOT), address=peer.getHostAddress();
        synchronized (active) {
            if (active.size()>=MAX_ACTIVE || !active.add(key)) return null;
        }
        try {
            PluginConfig policy=config.get(); long now=clock.getAsLong();
            if (policy==null || now<0 || !attempts.reserve(name,peer,now) || !preflight(name,address,policy,now)) return null;
            var vkClear=vk.experimentalWebClear(name);
            if (vkClear==null || vkChangePending.test(key)) return null;
            // Actual password and, when configured, replay-protected TOTP in Core.
            var core=store.createExperimentalWebProof(name,password,totp,now,policy.totpWindowSteps());
            if (core==null) {
                // Conservative: never clear game/IP failure counters on this web stage.
                throttle.registerFailure(name,address,clock.getAsLong());
                return null;
            }
            return new Proof(this,core,vkClear,name,address,policy);
        } catch (java.io.IOException | RuntimeException unavailable) { return null; }
        finally { synchronized (active) { active.remove(key); } }
    }
    /** Consumes Core proof once. No cookie or actual session is issued here. */
    Verified consume(Proof proof) {
        if (proof==null || proof.owner!=this) return null;
        synchronized (proof) {
            if (proof.consumed) return null;
            proof.consumed=true;
        }
        try {
            attempts.ensureUsable();
            long now=clock.getAsLong();
            if (now<0 || config.get()!=proof.config || !preflight(proof.name,proof.peer,proof.config,now)
                    || vkChangePending.test(proof.name.toLowerCase(Locale.ROOT)) || !vk.experimentalWebClearValid(proof.vk,proof.name)) return null;
            var identity=store.consumeExperimentalWebProof(proof.core);
            if (identity==null || !externalAllowed.test(identity)) return null;
            var verified=new Verified(this,identity,proof.vk,proof.config);
            return valid(verified) ? verified : null;
        } catch (java.io.IOException | RuntimeException unavailable) { return null; }
    }
    boolean valid(Verified verified) {
        if (verified==null || verified.owner!=this) return false;
        try {
            attempts.ensureUsable();
            var identity=verified.identity; String name=identity.playerName();
            return config.get()==verified.config && !vkChangePending.test(name.toLowerCase(Locale.ROOT))
                    && vk.experimentalWebClearValid(verified.vk,name) && externalAllowed.test(identity)
                    && store.experimentalWebIdentityValid(identity.accountId(),name,identity.securityRevision(),identity.coreEpoch());
        } catch (java.io.IOException | RuntimeException unavailable) { return false; }
    }
    private boolean preflight(String name,String peer,PluginConfig policy,long now) {
        // Shared game throttle/CAPTCHA checks are read twice, before and after hashing.
        if (throttle.check(name,peer,now).decision()!=AuthThrottle.Decision.ALLOW) return false;
        if (CaptchaChallenge.required(throttle.totalFailures(name),-1,policy.captchaAfterAttempts())) return false;
        return !TotpAccessPolicy.enrollment(policy.totpEnabled(),policy.totpRequired(),store.isTotpEnabled(name));
    }
}
