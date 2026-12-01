package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Isolated composition of Core credentials, factor, attempt journal and stable
 * account ID for appeals. Not installed in the plugin or an authorization API.
 * This does not provide proxy authentication, durable credential revocation,
 * moderator permissions, nor a publication fence; never expose it publicly.
 */
final class ExperimentalAppealWebSecurity {
    private static final int MAX_ACTIVE=2;
    private final RegistrationStore store;
    private final AuthThrottle throttle;
    private final ExperimentalWebAttemptJournal attempts;
    private final Supplier<PluginConfig> config;
    private final LongSupplier clock;
    private final Set<String> active=new HashSet<>();

    static final class Proof {
        private final ExperimentalAppealWebSecurity owner;
        private final RegistrationStore.ExperimentalAppealProof core;
        private final PluginConfig policy;
        private final String name, peer;
        private boolean consumed;
        private Proof(ExperimentalAppealWebSecurity owner, RegistrationStore.ExperimentalAppealProof core,
                      PluginConfig policy, String name, String peer) {
            this.owner=owner; this.core=core; this.policy=policy; this.name=name; this.peer=peer;
        }
        @Override public String toString() { return "AppealWebProof[redacted]"; }
    }
    static final class Verified {
        private final ExperimentalAppealWebSecurity owner;
        private final RegistrationStore.ExperimentalAppealIdentity identity;
        private final PluginConfig policy;
        private Verified(ExperimentalAppealWebSecurity owner,RegistrationStore.ExperimentalAppealIdentity identity,PluginConfig policy) {
            this.owner=owner; this.identity=identity; this.policy=policy;
        }
        RegistrationStore.ExperimentalAppealIdentity identity() { return identity; }
        @Override public String toString() { return "AppealWebVerified[redacted]"; }
    }
    ExperimentalAppealWebSecurity(RegistrationStore store,AuthThrottle throttle,ExperimentalWebAttemptJournal attempts,
                                  Supplier<PluginConfig> config,LongSupplier clock) {
        this.store=Objects.requireNonNull(store); this.throttle=Objects.requireNonNull(throttle);
        this.attempts=Objects.requireNonNull(attempts); this.config=Objects.requireNonNull(config);
        this.clock=Objects.requireNonNull(clock);
    }
    /** Socket peer must not be replaced by untrusted forwarding headers. Runs off game thread. */
    Proof prepare(String name,String password,String totp,InetAddress peer) {
        if (name==null || !name.matches("[A-Za-z0-9_]{1,16}") || peer==null) return null;
        String key=name.toLowerCase(Locale.ROOT), address=peer.getHostAddress();
        synchronized (active) { if (active.size()>=MAX_ACTIVE || !active.add(key)) return null; }
        try {
            PluginConfig policy=config.get(); long now=clock.getAsLong();
            if (policy==null || now<0 || !attempts.reserve(name,peer,now) || !preflight(name,address,policy,now)) return null;
            var core=store.createExperimentalAppealProof(name,password,totp,now,policy.totpWindowSteps());
            if (core==null) { throttle.registerFailure(name,address,clock.getAsLong()); return null; }
            return new Proof(this,core,policy,name,address);
        } catch (java.io.IOException | RuntimeException unavailable) { return null; }
        finally { synchronized (active) { active.remove(key); } }
    }
    /**
     * Test-only atomic issuance. issue must be short, in-memory and nonblocking;
     * never perform disk/network work or call arbitrary code under the Core monitor.
     * Failed issuance consumes the proof and must not publish a partial result.
     */
    <T> T complete(Proof proof,Function<Verified,T> issue) {
        Objects.requireNonNull(issue);
        if (proof==null || proof.owner!=this) return null;
        synchronized (proof) { if (proof.consumed) return null; proof.consumed=true; }
        synchronized (store) {
            try {
                attempts.ensureUsable(); long now=clock.getAsLong();
                if (now<0 || config.get()!=proof.policy || !preflight(proof.name,proof.peer,proof.policy,now)) return null;
                var identity=store.consumeExperimentalAppealProof(proof.core);
                if (identity==null) return null;
                var verified=new Verified(this,identity,proof.policy);
                return valid(verified) ? issue.apply(verified) : null;
            } catch (java.io.IOException | RuntimeException unavailable) { return null; }
        }
    }
    boolean valid(Verified verified) {
        if (verified==null || verified.owner!=this) return false;
        try {
            attempts.ensureUsable();
            return config.get()==verified.policy && store.experimentalAppealIdentityValid(verified.identity);
        } catch (java.io.IOException | RuntimeException unavailable) { return false; }
    }
    private boolean preflight(String name,String peer,PluginConfig policy,long now) {
        if (throttle.check(name,peer,now).decision()!=AuthThrottle.Decision.ALLOW) return false;
        // Until a web challenge exists, do not bypass game CAPTCHA.
        if (CaptchaChallenge.required(throttle.totalFailures(name),-1,policy.captchaAfterAttempts())) return false;
        return !TotpAccessPolicy.enrollment(policy.totpEnabled(),policy.totpRequired(),store.isTotpEnabled(name));
    }
}
