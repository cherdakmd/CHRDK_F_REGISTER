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
 * A game ban must not block authentication or appeals. Public forum write permission
 * is separate from identity and is not an atomic authorization fence.
 */
final class ExperimentalCoreWebSecurity {
    private final RegistrationStore store;
    private final AuthThrottle throttle;
    private final ExperimentalWebAttemptJournal attempts;
    private final ModerationLedger moderation;
    private final ModerationStore moderationStore;
    private final Supplier<PluginConfig> config;
    private final Predicate<RegistrationStore.WebVerifiedIdentity> externalAllowed;
    private final LongSupplier clock;
    private final Set<String> active=new HashSet<>();
    private static final int MAX_ACTIVE=2;

    static final class Proof {
        private final ExperimentalCoreWebSecurity owner;
        private final RegistrationStore.WebCredentialProof core;
        private boolean consumed;
        private final String name, peer;
        private final PluginConfig config;
        private Proof(ExperimentalCoreWebSecurity owner,RegistrationStore.WebCredentialProof core,String name,String peer,PluginConfig config) {
            this.owner=owner; this.core=core; this.name=name; this.peer=peer; this.config=config;
        }
        @Override public String toString() { return "CoreWebProof[redacted]"; }
    }
    static final class Verified {
        private final ExperimentalCoreWebSecurity owner;
        private final RegistrationStore.WebVerifiedIdentity identity;
        private final PluginConfig config;
        private Verified(ExperimentalCoreWebSecurity owner,RegistrationStore.WebVerifiedIdentity identity,PluginConfig config) {
            this.owner=owner; this.identity=identity; this.config=config;
        }
        RegistrationStore.WebVerifiedIdentity identity() { return identity; }
        @Override public String toString() { return "CoreWebVerified[redacted]"; }
    }
    /** Short-lived evidence for public posting only; never used to grant appeal access. */
    static final class ForumPermit {
        private final ExperimentalCoreWebSecurity owner;
        private final Verified verified;
        private final ModerationLedger.ExperimentalWebBanClear ban;
        private final ModerationStore.ExperimentalHealth health;
        private ForumPermit(ExperimentalCoreWebSecurity owner,Verified verified,ModerationLedger.ExperimentalWebBanClear ban,ModerationStore.ExperimentalHealth health) {
            this.owner=owner; this.verified=verified; this.ban=ban; this.health=health;
        }
        @Override public String toString() { return "ExperimentalForumPermit[redacted]"; }
    }
    ExperimentalCoreWebSecurity(RegistrationStore store, AuthThrottle throttle, ExperimentalWebAttemptJournal attempts, ModerationLedger moderation,
                                ModerationStore moderationStore, Supplier<PluginConfig> config,
                                Predicate<RegistrationStore.WebVerifiedIdentity> externalAllowed, LongSupplier clock) {
        this.store=Objects.requireNonNull(store); this.throttle=Objects.requireNonNull(throttle);
        this.attempts=Objects.requireNonNull(attempts);
        this.moderation=Objects.requireNonNull(moderation);
        this.moderationStore=Objects.requireNonNull(moderationStore);
        this.config=Objects.requireNonNull(config);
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
            var core=store.createExperimentalWebProof(name,password,totp,now,policy.totpWindowSteps());
            if (core==null) {
                throttle.registerFailure(name,address,clock.getAsLong());
                return null;
            }
            return new Proof(this,core,name,address,policy);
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
            if (now<0 || config.get()!=proof.config || !preflight(proof.name,proof.peer,proof.config,now)) return null;
            var identity=store.consumeExperimentalWebProof(proof.core);
            if (identity==null) return null;
            var verified=new Verified(this,identity,proof.config);
            return valid(verified) ? verified : null;
        } catch (java.io.IOException | RuntimeException unavailable) { return null; }
    }
    /** Authentication validity is independent of game bans and moderation storage. */
    boolean valid(Verified verified) {
        if (verified==null || verified.owner!=this) return false;
        try {
            attempts.ensureUsable();
            var identity=verified.identity;
            return config.get()==verified.config
                    && store.experimentalWebIdentityValid(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.coreEpoch());
        } catch (java.io.IOException | RuntimeException unavailable) { return false; }
    }
    /** A separate, point-in-time check for public forum writes, never for login or appeals. */
    ForumPermit forumPermit(Verified verified) {
        if (!valid(verified)) return null;
        try {
            var health=moderationStore.experimentalHealth(moderation);
            var ban=moderation.experimentalWebBanClear(verified.identity.playerName());
            if (health==null || ban==null || !externalAllowed.test(verified.identity)) return null;
            var permit=new ForumPermit(this,verified,ban,health);
            return forumPermitValid(permit) ? permit : null;
        } catch (RuntimeException unavailable) { return null; }
    }
    boolean forumPermitValid(ForumPermit permit) {
        if (permit==null || permit.owner!=this || !valid(permit.verified)) return false;
        try {
            var identity=permit.verified.identity;
            return moderationStore.experimentalHealthValid(permit.health,moderation)
                    && moderation.experimentalWebBanClearValid(permit.ban,identity.playerName())
                    && externalAllowed.test(identity);
        } catch (RuntimeException unavailable) { return false; }
    }
    private boolean preflight(String name,String peer,PluginConfig policy,long now) {
        if (throttle.check(name,peer,now).decision()!=AuthThrottle.Decision.ALLOW) return false;
        if (CaptchaChallenge.required(throttle.totalFailures(name),-1,policy.captchaAfterAttempts())) return false;
        return !TotpAccessPolicy.enrollment(policy.totpEnabled(),policy.totpRequired(),store.isTotpEnabled(name));
    }
}
