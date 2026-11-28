# PvP candidate: isolated Purpur integration checklist

Status: **not performed**. Unit tests use mocks and do not establish real event ordering, actual health loss, or immunity-frame behavior. Do not deploy this branch as a completed PvP patch or use these tests on a live economy/server.

## Preparation

- Use a separate offline test instance of the actual target Purpur build and Java version, with two consenting test players and only the intended CHRDK modules. Never connect a copy of production data to the production economy. Stop the production server normally and preserve a consistent backup before any future update; do not use `/reload`.
- Install a coordinated candidate build of Core, Claims, Guilds, Skills, Enchants, Artifacts, BattlePass and Common Goals, plus their normal dependencies. Keep the existing version/configs for rollback; do not mix old and new JARs on the candidate instance. The candidate has not been published as a release.
- Record server build, exact JAR versions/commit, module configuration, world PvP flag, claim positions, guild/group status, equipment and skill levels. Use disposable test data, not production player inventories or banks.
- Record both health **and absorption** before/after each hit, the protection result, damage source, final damage, control effects, and any guild fines. Final event damage by itself is not proof of actual health damage. Run trials with no other gear/effects first; repeat with normal defensive gear and skills.
- For a late-cancellation test use an isolated, explicitly instrumented test listener that cancels the original damage after the candidate's MONITOR handlers. Confirm its ordering in the test log. Never use a damage call as a permission probe and then try to undo it: guild sanctions can already be recorded.

## Required cases

| Case | Expected observation to verify |
| --- | --- |
| Allowed ordinary melee, no retaliation equipment | Original PvP damage follows the chosen PvE skill/build formula, with no mob-tier bonus and no PvE combat XP. |
| Enchants retribution alone, allowed hit | One attributed response, using the configured percentage of accepted final damage, still subject to normal defenses/protection. No extra weapon enchant chain or new PvP Skills weapon bonus on the response. |
| Thorn cloak alone, allowed hit | One attributed response at its configured base value, with normal defenses/protection and no secondary retaliation chain. |
| Both players have retribution and cloak | No recursive exchange or repeated delayed chains; inspect the number and order of all damage events. Check combined equipment on each player. |
| Original hit cancelled at a later listener, or final damage set to zero | No delayed retribution, cloak, iceward, weapon side effects or PvP lifesteal from that hit. |
| Protected claim, disabled PvP world, peaceful clan, ally and party | Existing direct-hit protections remain effective; area damage excludes allies/party. Automatic defensive response must not issue a guild fine; an intentional prohibited attack retains existing sanctions. Use only disposable guilds/bank data. |
| Target moves across a chunk boundary before the next tick | Verify damage response is still checked through protections at the destination; iceward direct control is skipped rather than applied across the boundary. |
| Logout, world change, game-mode change or respawn before response | Stale queued response must not affect the new session/state. Check both defender and original attacker. |
| Fatal original hit and immediate respawn | Record whether a dead defender's attributed retaliation is accepted before respawn, and ensure no response is delivered after respawn. Compare with the previous PvP behavior. |
| Back-to-back hits, small reflected damage, absorption, shield and no-damage ticks | Measure actual health/absorption and cooldown effects, not just events. Check whether delaying a response by one tick causes damage to be suppressed or alters strength/order compared with the previous behavior. |
| Thunderstrike on the primary victim | Use a healthy high-HP target and a primary hit larger than the enchant's 4 damage points, with no competing equipment effects. When the random thunderstrike activates, record whether a separate damage event is emitted and actual health/absorption change. Compare candidate with the pre-deferral implementation on the same isolated build; repeat with lower primary damage and existing cooldown. Do not change `noDamageTicks` or use generic-kill damage to make the test pass. |
| PvE mob attacker and existing armor/artifact effects | Verify original synchronous PvE behavior and values are unchanged. |
| Arrows, chain lightning, explosions, bleed and ability AoE | Test cancellation, attribution, collateral exclusions, duration, damage, knockback and interaction with protection/peace; confirm no PvE rewards for players. |

A passing checklist requires actual results for each applicable case, not just successful startup or CI. Record failures and retest the exact fixed candidate before any release decision.
