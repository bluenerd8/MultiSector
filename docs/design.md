# Starsector Multiplayer Mod: Design Notes

Working notes from the design discussion. Target: small friend-group co-op (roughly 2-8 players), host-authoritative, built as a Java mod.

---

## 1. Goals and scope

- Shared campaign world, host runs the real simulation.
- Clients are a presentation + input layer, not a second simulation.
- Realistic player ceiling: about 4-8 comfortable, maybe 12-16 stretched. The bottleneck is host CPU (Starsector sim + networking + the host also playing), not bandwidth.
- Shared-battle participation (multiple players in one fight) is the hard, unproven part. Treat it as a stretch goal.
- **Simultaneous play comes first (decided Dec 2026).** Aim for 4-6 players at once. When playing together and single-player accuracy pull apart, favour everyone playing at the same time: one player's battle, menu or pause never stops or slows the others' world. What a stopped player shouldn't lose (their colonies' growth and building, missions, crisis meter, money for time not played) is held for them instead. Bugs that only look like a trade-off (the host's fast-forward running on through its battles) are fixed outright.

### Suggested v1 vertical slice
1. One host, one client, syncing one ship's movement in a test scene.
2. Prove the tick / buffer / reconcile loop in isolation.
3. Then wire into the campaign layer (fleet positions, faction relations).
4. Economy, then diplomacy, then combat hit-registration.

---

## 2. Core architecture

**Clients propose, host disposes.**

| Direction | What flows |
|---|---|
| Client -> Host | Intents (move, fire, trade, fleet order), never "here is my new state" |
| Host -> Client | Resolved outcomes plus ambient world deltas |

- Host runs the normal Starsector game loop, fed by remote intents instead of one local keyboard.
- Client predicts only its **own** ship for responsiveness, then reconciles with the host's result.
- Everything else (other fleets, factions, markets) is **received state, not simulated state**.

### Trust model
For a trusted friend group, relaying real client positions is acceptable. Add cheap sanity checks (reject impossible speed or teleports) instead of full intent simulation.

---

## 3. Data model: save vs runtime slate

- **One master save**, owned by the host. No per-player auxiliary save files to merge.
- A **custom runtime slate** holds only sync-relevant mutable state (fleet positions, faction relations, market ownership, player slots).
- A **converter** bridges slate and the real Starsector save format.
  - Build save -> slate first. Slate -> save is only needed when the host persists a session, and it is easier to get subtly wrong.
- Client "player context" is runtime only (which fleet it controls, UI state, prediction buffers). Not persisted as its own save.
- Join flow: full snapshot once, then deltas only. Reconnect: host retains the player slot.
- Per-player settings (keybinds, cosmetics) can live in a small local config file.

---

## 4. What to sync and how often

| Tier | Frequency | Examples | Transport |
|---|---|---|---|
| Fast | every tick | ship position/velocity in active view | unreliable UDP |
| Event | on action | fleet orders, weapon fire, trade resolved | reliable channel |
| Rare | on change | faction relation shift, colony ownership, spawns | reliable channel |
| Once | on join | full snapshot | reliable (TCP is fine) |

- Add low-frequency state hashes/checksums to catch drift, resync only on mismatch.
- Battles a client is not in: send only the auto-resolve **outcome** (winner, losses), not blow-by-blow.

### Economy
- Daily-tick cadence, so it lives in the slow tier.
- Host computes final prices; client displays already-parsed results (buy/sell price, stock).
- Prefer **pull on market open**, with a light refresh if older than one in-game day.
- Concurrent trades in one tick resolve **sequentially**, with the market updating between each intent. The second seller gets the post-first-sale price. Use a deterministic tie-break (arrival time, then player ID).
- UI cue: show the price as "pending" after the player submits, so a stale display does not feel like a scam.

---

## 5. Timing model

### Logical ticks, not synced wall clocks
- Everyone counts ticks from a shared starting reference.
- Clients tag intents with "my tick T".
- Host periodically sends "you should be at tick N" to correct drift.

### Buffer window (starting point ~100ms, configurable)
- It is a **catch window on a fixed timeline**, not a delay added on top of ping.
- Inputs arriving before the window closes are folded into that tick. Late ones go to the next tick.
- Add a small grace margin (5-10ms) before locking in a tick.
- Treat the value as host-configurable. Start static, consider adaptive sizing later.
- Same-region friends can likely go tighter (50-80ms). Mixed-region groups may need wider.
- Route the **host's own inputs through the same queue** to remove host advantage.
- The simulation never freezes waiting on a client. Broadcast and move on; acks are asynchronous bookkeeping.

### End-to-end barter latency (rough)
A -> host (one-way) + remaining buffer + host -> B (one-way) is roughly 150-200ms, which is fine for trading.

---

## 6. Prediction, interpolation, correction

- **Prediction**: own ship only, purely local, never sent as truth.
- **Interpolation**: render other entities ~100ms in the past, smoothed between received snapshots.
- **Dead reckoning**: send position + velocity + heading + optional target, so extrapolation between packets is better.
- **Lite rollback** (optional, narrow): only for combat hit registration.
  - Host keeps ~200-300ms of position history for ships in that fight.
  - Rewind the target to the shot's timestamp, check the hit, resolve.
  - Not for fleet AI, economy, or campaign state. Blast radius is too large.
- **Full rollback and dual parallel saves**: rejected. Require deterministic re-simulation and roughly double the CPU cost, and Starsector's engine was not built for either.

---

## 7. Fleet AI and aggro

- AI decisions are committed, not retroactively rewritten.
- Re-evaluate on a fixed decision cadence (about 1-2s). Too slow feels sluggish; too fast causes flip-flopping.
- Use **hysteresis**: different thresholds to enter and leave aggro (e.g. aggro at 500 units, disengage below 300).
- The host may feed player trajectory into the decision as better input, but the output is still one clean committed decision.
- To other players this reads as a patrol noticing you after a beat, not a glitch. Correction is forward-only.

---

## 8. Networking stack

| Option | Verdict |
|---|---|
| `java.net` raw sockets | Works, but you hand-roll reliability and channels |
| **KryoNet** | Recommended starting point: TCP + UDP in one library (`sendTCP` / `sendUDP`) |
| Netty | Powerful, probably overkill for a first version |
| KCP (Java port) | Worth knowing if KryoNet's latency profile disappoints later |
| ENet / Photon etc. | Overkill |

- Dual channels are normal: unreliable for positions, reliable for intents and events.
- An optional separate HTTP endpoint (`com.sun.net.httpserver.HttpServer`) only makes sense for external tooling.

> **Update:** see section 12. The game's mod sandbox probably rules out KryoNet.

---

## 9. Existing mods and references

- **moi75ts/multiplayer** (GitHub): experimental campaign POC, client-server, server holds world state. Listed limitations include no AI fleets, no missions, and matching seeds required. Latest release seen: 0.3.6.
- **AyoKeito/starsector-coop** (GitHub): two-player campaign co-op, host runs the world and the guest mirrors it. Each player fights their own battles; two players piloting in the same battle is not supported in the release described.
- **Cooperative Multiplayer Combat** (forum thread topic 11598): an old archived description (0.7.2a) describes a local shared-screen setup (a second pilot's ship is tagged "player2" and uses separate keybinds). Later versions may differ, so I did not verify how the current version works. The forum page was not fetchable (HTTP 402).
- Licensing: check each project's license before copying code. Learning from approaches is fine.

---

## 10. Suggested project layout

```
src/multisector/
  MultiSectorModPlugin.java   entry point (BaseModPlugin hooks)
  net/
    NetworkManager.java       host/client roles, connections
    PacketSerializer.java
    SyncSession.java          tick loop, send/receive queues
  intents/
    Intent.java
    FireWeaponIntent.java
    FleetOrderIntent.java
    TradeIntent.java
    IntentResolver.java       host-side validate + apply
  state/
    FleetState.java
    FactionState.java
    MarketState.java
    StateDiffer.java
  sync/
    DeltaEvent.java
    FleetMovedEvent.java
    FactionRelationChangedEvent.java
    EventBroadcaster.java
  client/
    PredictionEngine.java
    PuppetStateManager.java
  combat/                     optional lite rollback
    HitPredictor.java
    HitHistoryBuffer.java
    HitResolver.java
    HitCorrection.java
```

Start with 4-5 files (ModPlugin, basic NetworkManager, one Intent, one DeltaEvent, a naive StateDiffer) and get one round trip working before growing the rest.

---

## 11. Open questions

- Scope of sync per client: whole sector, or only nearby systems?
- Fixed vs adaptive buffer window.
- How a second player joins an in-progress battle (control handoff, camera, ship assignment). No proven reference exists yet.
- ~~Which Starsector API version to target.~~ Decided: 0.98.5a (section 12).
- Exact save XML structure for fleets and factions. Inspect a real save before writing the converter.

---

## 12. Decisions since

- **Target: Starsector 0.98.5a-RC8, Java 17.** The game ships a full Azul Zulu 17 JDK in `jre/`, which the build uses.
- **The mod sandbox.** Starsector loads mod jars through `com.fs.starfarer.loading.scripts.ScriptClassLoader`, which refuses classes from some JDK packages. Strings in the engine jar list `java.lang.reflect` (except `Type`), most of `java.io` (with an allowlist of basic streams), `java.nio.file`, `javax.script`, `java.util.prefs` and `sun.reflect.misc`. `java.net` is not listed. Bundled libraries are loaded the same way, so the rules apply to them too.
- **Consequence for KryoNet.** Kryo's serializers rely on reflection, so KryoNet probably will not load from a mod jar. The plan is a small hand-written network layer on `java.net` sockets with packets packed into `ByteBuffer`. Fallback: put KryoNet on the game's classpath through `vmparams`, which bypasses the sandbox but means every player edits that file.
- **Sandbox probe.** `multisector.probe` tests each candidate API at startup and logs PASS/BLOCKED to `starsector.log`. Its results replace the guesses above.
- **Connection model.** Direct connection to the host's IP on port 7777 (TCP + UDP). Hamachi is the primary supported setup. Hamachi-driven constraints:
  - the host binds the wildcard address so the Hamachi adapter is included
  - UDP payloads are capped at 1200 bytes (Hamachi's adapter MTU is 1404)
  - the firewall rules are port-based on all profiles, because Hamachi is usually classed as a Public network

  See [networking.md](networking.md).
- **The shared world is the host's save (replaces "save -> slate converter" for joining).** The map isn't synced piece by piece. Everyone loads the same save, so the game's own loader rebuilds the world. A friend's game then shows the host's live state on top of it.
  - Mod code can't touch files (sandbox) and the API can't load a specific save. So an external **launcher** (Swing, run on the game's own Java, `multisector.launcher`) shares the host's save on port 7778 and downloads it into the friend's `saves/save_MultiSector_<host>`. It sets the save date to now, so the main menu's Continue loads it.
  - The launcher tells the mod what to do through `saves/common/multisector_session.json.data`, which the mod reads with the sandbox-safe `readTextFileFromCommon`. On load, the mod hosts or joins by itself if the loaded save's character name matches and the file is under 12 hours old.
  - Next: give each player their own fleet. The API has `SectorAPI.setPlayerFleet`, and the host's fleet becomes a puppet on clients.
- **Wire basics (`multisector.net`).** Every packet starts with magic `MSEC` plus a protocol version. TCP messages are length-prefixed frames. `NetTest` is a standalone tester using the same format.

---

## 13. Shared time, pause and joining

Every player runs the real Starsector simulation on their own copy of the world. Nothing stops two copies from drifting apart in time: each pauses for its own menus, fast-forwards on its own, and a friend's copy starts at whatever moment the host last saved. So the first thing synced is **time**.

### One clock, owned by the host

- The host keeps a **shared clock** (`net.SharedClock`). While the host is on the campaign map, the host's own game is the truth, and the shared clock is re-anchored to it every frame.
- The shared clock runs on **real time**, not on the host's game loop. Starsector freezes the campaign while a market, dialog or core screen is open. If the shared clock were simply the host's clock, every friend would freeze whenever the host went shopping. Instead it keeps going, and the host catches up when the menu closes, just like everyone else.
- The host sends the clock (`CLOCK`: timestamp, rate, paused/fast/held flags, who changed it) over UDP 10 times a second. A lost packet doesn't matter, because the next one carries the full state.
- Friends extrapolate it by `rate x (time since arrival + ping/2)`. If their own date is more than 3 game hours off (1 minute while stopped), it is set to the host's. Ping jitter is far below that, so normal play sees no corrections.
- The date is set exactly through the clock's calendar (`CampaignClockAPI.getCal()`) plus `CampaignClock.advance(0)`, which copies the calendar into the timestamp. `CampaignClock` is one of the game's unobfuscated classes.

### Pause and fast-forward

| Action | Effect |
|---|---|
| Anyone presses pause on the map | Everyone pauses (`PAUSE_REQUEST` -> host -> clock) |
| Anyone unpauses | Everyone resumes |
| Anyone presses Ctrl+Space anywhere: the map, a dialog, market or menu, or a battle | Everything pauses for everyone except battles under way, or resumes (section 71). The keyboard is read directly, because dialogs take the normal input. Plain Space would fire while typing. |
| Someone opens a menu, market or dialog | Only their game pauses. The world clock keeps going, and they catch up after. |
| Host fast-forwards | Shared clock runs at `campaignSpeedupMult`. Friends are told to fast-forward too; anyone who doesn't gets their date stepped forward. |
| Friend fast-forwards alone | Disabled: their `campaignSpeedupMult` is set to 1 unless the host is fast-forwarding, so they can't run ahead. (If the engine caches that setting, the 3-hour correction still pulls them back.) |

A pause counts as "pressed on the map" when it changes while no dialog, menu or core tab is open. Pauses the game makes for its own UI are never shared.

### Joining: why a downloaded save was a problem, and the fix

The old flow: the friend downloads the host's save file, which is the world as of the host's **last save**, possibly hours old. It then takes minutes to start the game and load. The friend's copy then ran its own clock from that point. Two friends joining at different times ended up at different dates, and whoever loaded the newer save was "ahead".

The fix has three layers. Each one alone helps; together they make a join exact.

1. **Fresh save on download.** The friend's launcher says it's starting a download (`LOBBY_HELLO` purpose byte). The host's launcher asks the host's own game over loopback (`LOCAL_SAVE` on the game port) to save now, waits for the files to settle, then shares that. The friend gets the world as it is, not as it was.
2. **Hold while joining** (`holdWhileJoining`, on by default). The same request also holds the shared clock: everyone pauses until that friend connects in-game, so they arrive in exactly the world they downloaded. Anyone can unpause to stop waiting, and the hold gives up after 10 minutes.
3. **Catch-up on connect.** However the friend got their save, the first clock packet sets their date to the shared one ("Moved the date forward 3.2 days to match the host's world"). Nobody can be ahead of or behind the host. This also covers reconnecting with an older or newer save of the same world.

What layer 3 does *not* fix: if the save was behind, the friend's NPC fleets, markets and events are where they were at that older moment, and the jump only moves the date. Layers 1 and 2 avoid that gap for joins. Ongoing drift needs entity sync (below).

### Player fleets: positions and ships

- Positions: unchanged (`FLEET_STATE` / `WORLD_STATE`, 10 Hz UDP, dead-reckoned puppets).
- Ships: each fleet's hull list (flagship first) goes over TCP as `FLEET_COMP`, only when it changes. The host relays it and sends everyone's to a new joiner. Position packets carry its hash, so a puppet rebuilds its ships when they buy, sell or lose one. Hulls a game doesn't have are skipped, and an unknown flagship gets a stand-in.

### Next: NPC fleets and the rest of the world (first part done: section 14)

Each copy still simulates its own NPC fleets, with its own randomness, so after a join they drift: different patrols spawn, and fleets wander differently. The plan, in order:

1. **Matched fleets, nearby only.** Fleets that existed in the shared save have the same `getId()` in every copy. For the star system (or hyperspace area) each friend is in, the host sends those fleets' position, velocity and destination a few times a second. The friend's copy steers its matching fleet there and turns off that fleet's own AI movement.
2. **Host-only and friend-only fleets.** A fleet the host spawned after the save doesn't exist on friends, so it shows as a puppet (like player fleets). A fleet a friend's copy spawned that the host doesn't have is hidden, or the friend's spawners are turned off.
3. **Composition and state**: ship list, faction, and the assignment text ("patrolling", "returning to ..."), sent on change, like `FLEET_COMP`.
4. Later tiers from section 4: markets on open, faction relations on change, battle outcomes.

Interacting with an NPC fleet on a friend's copy (talking to it, fighting it) is where this gets hard, because the host must resolve it. That comes after the position sync works.

---

## 14. Planets and NPC fleets

### Planets

Planets, stations, moons and asteroids exist identically in every copy, since they come from the save. Their orbits don't follow the date, though: each frame the game turns every orbit by that frame's time (`CircularOrbit.advance`). So whenever the clock sync jumps a game's date (catching up after a menu, or on joining), `ClockAccess` also turns every non-fleet orbit by the same game time. Every copy starts from the same angles in the save, so planets then sit in the same place on every player's game. Jumps under one game hour skip this pass.

### How the game makes NPC fleets (why this is narrow)

- `RouteManager` keeps most NPC traffic (patrols, traders, raiders) as abstract routes. It turns a route into a real fleet only within **1.6 ly of the local player's fleet** and removes it beyond 3-4 ly. Other managers (for example `DisposableFleetManager`) also spawn near the local player only.
- So the host's game has no fleets at all around a friend who is somewhere else, and each copy rolls its own fleets around its own player.
- A fleet spawned after the save gets a new random id on each copy. Only fleets that were already in the save share an id.

### What syncs now: star systems shared with the host

While a friend is in the **same star system as the host** (`NpcSync`):

| | Host | Friend |
|---|---|---|
| Fleet details | `NPC_INFO` over TCP when a fleet appears or changes (id, faction, name, variant and hull per ship), `NPC_GONE` when it leaves, `NPC_RESET` when the host changes system. All re-sent every 15 s as a safety net. | Kept per handle |
| Positions | `NPC_STATE` over UDP, 10 Hz, only to friends in that system | Glide toward them, predicted with the shared clock's speed |
| Fleet in the save (same id) | - | The friend's own copy is steered: AI off, orbit detached, moved to the host's position. Restored afterwards. |
| Host fleet the friend doesn't have | - | A stand-in fleet ("mirror") with the same faction, name and ships |
| Friend's own extra fleets | - | Hidden: detected range x0 (the stat "Go Dark" lowers), AI off, held in place. Given back untouched afterwards, so routes and managers never notice. |

Safety rules:
- Nothing is saved. `beforeGameSave` releases everything; the next frame sets it up again.
- Stations, player fleets and puppets are never touched, and a fleet in a battle is never hidden or taken over.
- Host-driven fleets open a short note instead of the talk/fight dialog (`NpcInteractionGuard`), because the host can't resolve those interactions yet. In shared systems NPCs also leave friends alone: on the host, friends are puppets that NPCs ignore.
- `syncNpcFleets: false` turns all of it off.

### Not covered yet

- **Hyperspace.** The host's fleets there only exist within a few ly of the host, so the shared area needs a distance rule rather than "same system". Next after this is tested.
- **Systems the host isn't in.** Each friend's game still runs its own fleets there.
- **Interacting** with host fleets (fights, trades, hails). Step 2: the friend fights on their own PC and the host applies the outcome.

### Dialogs: the world keeps running

Decision: a dialog (market, planet, hail, cargo or refit screen) pauses only the player who opened it. The shared clock keeps going, and their game catches up when they close it. Pausing everyone would stall the group most of the time, because Starsector opens a dialog for nearly everything.

- **Docked at something that orbits** (planet, station): the player's position packets carry `dockedAt` (the entity id, the same in every copy) plus their offset from it. Other games draw that player's fleet riding along with the planet. When the dialog closes and the date catches up, `Docking.reattach` puts their own fleet back at the same offset after the orbit catch-up.
- **Talking to a fleet:** the fleet being talked to stays frozen, and so does the player's own fleet. Friends can't open host-driven fleets yet. Letting them would need the host to apply battle results; otherwise a fleet a friend destroyed would reappear. A per-fleet claim (freeze only that fleet, and tell a second player someone is already dealing with it) comes with battle results.
- **The host in a dialog:** Starsector stops the host's whole campaign, which would also freeze every NPC fleet that friends in the host's system are watching. So while the host is in a dialog or menu, the game is unpaused, and a friend is in the host's system, `NpcSync` moves those fleets itself in real time (`fleet.advance`, at most 0.1 s per step). It skips the fleet the host is talking to and fleets in a battle. Meanwhile the host's fleet is flagged as ignored by other fleets, so nobody tries to start a second encounter; the flag is removed when the dialog closes and before any save. Only fleets move: spawning, NPC battles and the economy wait for the host to close the dialog. `moveFleetsDuringHostDialogs: false` turns just this off.

---

## 15. Friends' actions reach the host: fleet locks and battles

### Locks

When a player opens a dialog with an NPC fleet in a shared star system, that fleet is locked: held in place on every game, and nobody else can open it.

1. **Friend clicks a host fleet:** `NpcInteractionGuard` opens a short "reaching the host" step and sends `CLAIM_REQUEST(handle)`.
2. **Host** (`FleetLocks.hostFrame`) refuses if another player holds it, if the host is talking to it, or if it's in a battle, and says who has it. Otherwise it freezes the fleet (AI off, held at its spot, `$multisector_claimedBy` set to the player's name) and answers `CLAIM_REPLY` with the fleet's **exact copy**: every ship's loadout (`ShipJson`, shared with the character export), officer, readiness and hull damage, plus each ship's host member id. This can exceed 32K chars, so it uses `Protocol.putLongString`.
3. **Friend:** the stand-in is rebuilt as that exact copy, then the game's own `FleetInteractionDialogPluginImpl` takes over. Talking, fighting, pursuing and looting all work as normal on the friend's PC.
4. **When that dialog closes**, `FleetLocks.friendFrame` compares the ships left with the copy. No losses: `CLAIM_RELEASE`. Otherwise: `BATTLE_RESULT` with the host member ids of the lost ships.
5. **Host** removes those ships from its real fleet. If none are left, it despawns the fleet with reason `OTHER`, not `DESTROYED_BY_BATTLE`: bounty and mission listeners expect real battle data with that reason. Then it unfreezes and tells everyone. The normal NPC sync then updates or removes the fleet on every game.
6. Until the host's update arrives (or 5 s pass), the friend doesn't re-create a stand-in for that fleet, so a destroyed fleet can't flash back.

Safety: a player leaving frees everything they held. Holds end after 20 minutes regardless. Freezes are lifted before every save and re-applied next frame. If the request times out, it's released in case the host's yes was still on its way. The host clicking a fleet a friend holds is told who has it, and fleets the host keeps moving during its own dialogs skip held ones.

### What fleets say they're doing

A held fleet's tooltip used to keep its old order ("travelling to Jangala") while it sat still. Now the host sets the fleet's action text to "interacting with <player>" while it's held, and while the host itself is talking to it, then puts its own text back on release. `NpcInfo` also carries each fleet's status, so every friend's copy shows the host's text, whether it's a held fleet or just its real order. Re-sent within a second when it changes; not part of the info hash, so ships aren't rebuilt for it.

### Hidden fleets

The friend's own extra fleets in a shared system were only made undetectable. Next to a planet the game could still show them, which looked like fleets spawning around a docked friend. They're now also parked 150,000 units out (orbit detached), and put back exactly where they were afterwards. The first 30 hidden per shared stretch are named in the log ("hiding this game's own ...").

### Still to do

- Markets: show the host's stock on open, and send purchases and sales back.
- What a friend gains from battles (loot, XP, reputation) stays on their own game. Reputation is per player anyway: each friend has their own standing.
- Hyperspace sharing.

---

## 16. Markets, exact player fleets, visibility

### Markets (`MarketSync`)

The host's markets are the real ones, in every star system (the economy runs everywhere, not only near players).

- **A friend opens a market:** `MARKET_REQUEST(marketId)`. The host first calls each shared submarket's `updateCargoPrePlayerInteraction()`, so a friend's visit restocks it if due, just like the host docking. It then answers `MARKET_SNAPSHOT`: every stack (commodities, weapons, fighter LPCs, special items), every ship for sale (exact, with the host's member id), and each commodity's combined trade-mod quantity, which is what shifts prices after player trades.
- **The friend's game** replaces its shared submarkets' stock and ships with that. It marks them as just restocked (`setSinceLastCargoUpdate(0)`, `setSinceSWUpdate(0)`), so opening the trade screen doesn't re-roll the stock locally. It also lines up prices with one temporary trade mod per commodity (`multisector_sync`). If the snapshot arrives after the trade screen is already open, it's skipped, so stock never changes under an open screen.
- **Each trade a friend makes** is reported by the game (`reportPlayerMarketTransaction`, via a transient `TradeReporter`) and sent as `MARKET_TRADE`: items sold and bought, ships sold (exact) and bought (host ids). The host adds and removes the stock, then applies price impact with the same rules as `BaseSubmarketPlugin.reportPlayerMarketTransaction`, minus its reputation and smuggling bookkeeping. That bookkeeping belongs to the friend and stays on their game.
- Storage and other free-transfer submarkets are personal, so they're never shared.

Both games start each trade from the same stock and trade pressure and apply the same rules, so they end up with the same stock.

### Exact player fleets

`FLEET_COMP` now also carries each ship's exact loadout (`ShipJson`, minus readiness and hull damage, which change constantly). It's rebuilt at most every 2 s, and immediately when ships come or go. Puppets are built from it, so other players' fleets have the right ships, weapons and strength in tooltips, instead of bare hulls.

### Visibility

Puppets used `setSensorProfile`, which the game recalculates every frame, so a distant player turned into an unidentified sensor contact. Puppets now get a large flat bonus on the detected-range and sensor-profile stats, plus transponder on: always visible with full details. A puppet now hides after 10 s without updates (was 5), since jumps can take a few seconds.

### Next: wreckage and other spawned objects

Battles leave debris fields, derelict ships and cargo pods, but only on the game where the battle was fought. A friend's battle wreckage exists only for them, and the host's only for the host. The plan is a "shared objects" sync shaped like the NPC fleet one:

1. Objects from the save have the same id everywhere and need nothing.
2. For objects created later in a shared system (`Tags.SALVAGEABLE`; `Entities.WRECK`, debris fields, cargo pods), the host publishes their type and contents (derelict ship data, debris parameters, pod cargo). Friends show matching copies and hide their own extras, the same way NPC fleets work.
3. A friend's battle sends its wreckage to the host along with the losses. The host creates it, so it becomes shared.
4. Salvaging a shared object takes a lock, like fleets, and the host removes it when done.

## 17. Players talking and trading (`PlayerTalk`)

### Hailing

Clicking another player's fleet (a puppet) never opens the game's fleet encounter, which could start a fight with a stand-in. `NpcInteractionGuard` opens a hail instead:

1. The caller's dialog says it's hailing, and sends `hail` to that player (`PLAYER_MSG`, relayed by the host, which stamps the real sender).
2. The callee's game opens a dialog straight away if they're on the map, like an NPC fleet pulling them over. If they're in a dialog, menu or battle, it answers `wait` and opens as soon as they're free. It gives up after 55 s; the caller gives up after 60 s without an answer (restarted by `wait`).
3. The callee answers or declines. Either side can cancel or leave at any point, and the other side is told (`cancel`, `decline`, `end`). A dialog closed any other way counts as leaving.
4. If two players hail each other at the same moment, the one with the lower id answers the other's hail.

One conversation at a time: a hail to someone already talking is declined as busy.

### Time while talking

No shared pause. Both players sit in a dialog, so both fleets hold still: their games are paused locally, as for any dialog. Their puppets stay put on everyone else's map, and other fleets ignore puppets. The world keeps going for everyone else, which matters with 3+ players. Anyone who wants the whole world stopped can press Ctrl+Space in the dialog.

### Offers

Trading is by offers: credits (fixed steps), cargo (the game's cargo picker, on a copy of the cargo), or ships (any but the flagship; officers stay with the sender, unassigned, and AI cores go back to the sender's cargo).

- What's offered leaves the sender's fleet at once and is held aside (escrow, in memory).
- The receiver alone decides: `answer ok`, and it arrives, or `answer no`, and it goes back. So nothing ends up in both fleets or in neither. Ships and items the receiver's game doesn't have (a missing mod) are listed in the answer and go back.
- When a conversation ends, the receiver turns down anything still open. If the receiver leaves the game (`left`, sent by the host for anyone who disconnects), or the session ends, the sender gets everything back.
- Known gap: what's held aside isn't in a save made during the offer. Saves don't normally happen in dialogs.

### Not yet: fighting together

Battles run in the combat engine, outside the campaign, and syncing real-time combat is a separate, much larger project. A smaller step that fits the current design: when a player fights near a friend, add the friend's exact ships (already sent for puppets) as an allied AI fleet in that battle, then send the friend their losses, the same way NPC battle results reach the host.

## 18. Whose world: first come, hyperspace groups, and shared objects

### The problem

Every game makes up its own NPC fleets around its own player. Until 0.0.19 the host's world always won, and only inside a star system. That broke in two ways in play:

- **Hyperspace wasn't shared.** A friend was attacked by pirates that existed only on their game.
- **Arriving second swapped the world.** A friend explored a system alone, then the host arrived. The friend's whole local world (the fleets around them, mid-chase) was swapped for the host's. Save fleets that both games had kept the friend's ships and status, so the two views never fully matched.

### Owners (`ZonePlanner`, on the host)

The host decides, 10 times a second, whose world each player follows, and sends the plan (`ZONES`) when it changes and every 2 s:

- **Star system:** the owner is whoever has been in the system longest, and stays the owner until they leave. Ties go to the lower id (the host is 0). So whoever arrives second sees the first player's world, and the first player's world doesn't change under them. When the owner leaves, the next player in line takes over, and their own fleets come back.
- **Hyperspace:** players within 4,000 units (2 ly) of an owner follow the one who has been in hyperspace longest. They stop following beyond 5,500 units (2.75 ly), so the edge doesn't flip back and forth. Players further apart run their own hyperspace, which is unavoidable: a game only creates fleets around its own player, so nobody else's game has those fleets.

### Publishing (`NpcSync`), now any player

Any player with followers publishes their fleets: every NPC fleet in a system, or those within 8,000 units in hyperspace. That includes a friend whose world the host follows. `NPC_RESET`/`INFO`/`GONE` carry the publisher's id; the host relays a client's to all other clients, and keeps them in case it follows that client itself. `NPC_STATE` datagrams go client → host → the players following that publisher in that location.

A follower:

- steers its own copy of a save fleet (same id) to the owner's position, **and now gives it the owner's ships, name and faction**. Before, it kept its own ships, so a fleet that fought on one game but not the other looked different;
- shows a stand-in for any other owner fleet;
- hides its own extras: all of them in a system; in hyperspace, only those within 7,500 units of the owner.

### Locks (`FleetLocks`)

Lock requests go to the fleet's owner, not always the host. They travel on a new lock channel of `PLAYER_MSG`, relayed by the host: `claim`, `reply` (with the exact copy), `release`, `result` (ships lost), and `left` when a player disconnects.

### Shared objects (`WorldObjects`)

Each game checks the place its player is in once a second. When an object of these kinds appears, changes or goes, it sends a `WORLD_EVENT` to the host. The host applies it to its own world and relays it, so every world gets it, wherever its player is:

| Object | Created elsewhere | Changes passed on | Removal |
|---|---|---|---|
| Debris field (battle or other) | yes: size, density, salvage value and drops, recoverable ships, salvage seed | density, salvaged | yes |
| Derelict ship ("wreck") | yes: ship (stock variant or exact), condition, lifetime | | yes |
| Cargo pods | yes, with cargo | cargo | yes |
| Comm relay, nav buoy, sensor array (incl. makeshift) | yes: type, owner, orbit | owner, hacked | yes (deconstructed) |
| Stable location | yes, with orbit | | yes (built on) |
| Anything else salvageable from the save | no | | yes |

Objects created elsewhere get the same id, so later changes reach them. Arriving somewhere only takes stock, so nothing already there is reported as new. Changes we apply update what we've seen, so they don't echo back. Changes to the object the player is in a dialog with wait until the dialog closes. Mission-critical objects (`$missionImportant`) are left alone.

Known gaps: objects aren't locked while salvaged, so two players salvaging the same thing at the same moment can both get the loot. Objects owned by a player go by that player's name (`"@name"`, section 76): their own game shows them as "player", every other game as their colour's faction.

### Player fleets are enforced

A player's fleet is only ever what that player's own game says. On everyone else's game it's a puppet, and puppets are now guarded:

- The ship list carries each ship's readiness and hull damage, to the nearest 10%, along with the exact loadouts.
- While a newer ship list is on its way (the position update with its new hash can arrive before the list over TCP), the puppet keeps the last list. Before, it fell back to the flagship alone for that moment.
- Once a second, each puppet is checked against what it was built from: the same ship objects, flagship, and a loadout signature (hull mods, s-mods, weapons, wings, vents, capacitors, mothballed). Anything this game changed (a hyperspace storm, a script, a battle it was somehow pulled into) is restored: the fleet is rebuilt exactly, and drifting readiness or hull damage is put back. A puppet the game despawned is put back too. Restores are logged (5 per puppet at most).
- Nothing in MultiSector writes to your own real fleet except a trade you accept or offer.

## 19. Fighting together (`JointBattle`)

The message-by-message protocol, and who owns which state, is in [joint-battle-protocol.md](joint-battle-protocol.md).

Like the Co-op mod's battles, but each player keeps their own ships. The battle runs on one game, the **leader's**: whoever's fleet is in it.

1. While the leader is in a battle dialog, every other player whose fleet is within 2,000 units is asked to join (`ask`, on a new battle channel of `PLAYER_MSG`). A player who is busy (in a dialog, a menu or their own battle) declines automatically.
2. The other player's game opens a dialog: **Join the battle** or **Stay out**. Joining sends their fleet exactly: loadouts, officers, their own character on the flagship, readiness, damage, member ids (`join`).
3. The leader's game rebuilds that player's puppet as the exact copy, stops guarding it (`PuppetManager.holdForBattle`), and adds it to the battle on the leader's side (`BattleAPI.join`). It's an allied fleet: the battle AI deploys and fights it, and the leader can't pilot it. The game already keeps allied ships out of the leader's post-battle recovery. A join that arrives once combat has started is refused (`late`). The leader's dialog says who's coming, so they can wait before engaging.
4. While someone has joined, battle set-up (`pickBattleCreationPlugin`, MOD_GENERAL) is the game's own `BattleCreationPluginImpl` plus a combat plugin. Once a second it sends each joiner the state of every one of their ships (reserve, fighting with hull %, retreating, retreated, disabled, destroyed). It carries out a joiner's **retreat** order on all their ships. Campaign scripts don't run during combat, so the plugin also reads battle messages.
5. When the battle is done (`isDone`, or the leader's fleet is out of it), the leader compares the puppet with the copy it was given and sends a `result`: ships lost, and hull and readiness for those that came back. The joiner's game applies that to their real fleet. If every ship was lost, the flagship survives at 10% hull and no readiness, because a player can't be left with no fleet. If only the flagship was lost, the player moves to another ship. The puppet then goes back to showing their ships as they are.
6. A leader who leaves the game mid-battle leaves the joiner's fleet untouched. A joiner can stop waiting after two minutes of silence. A result that arrives later is still applied.

Both players sit in dialogs meanwhile, so neither fleet moves.

### Not yet

- **Piloting your own ship** in someone else's battle. That's what the Co-op mod gets from screen sharing. Here it would need the battle running (or at least shown) on both games, with controls sent across: a project of its own.
- **Loot and experience are shared by damage done**, the game's own way with allies (`JointShares`, section 70). Reputation effects with the enemy's faction apply to the leader only.

## 20. Battle view, piloting, and more of the world shared

### Seeing and piloting a joint battle (`JointCombat`)

Like the Co-op mod, but across two games instead of one shared screen. The battle still only happens on the leader's game; the joiner gets a live view of it and flies their own ship.

**Leader's game** (`JointCombat.Leader`, a combat plugin added while someone has joined):

- Announces each ship as it enters the battle (`cship`: exact loadout, side, whether it's the joiner's, whether it's the one they pilot) and drops ships that leave (`cgone`). Fighters and station modules come with their ship.
- Streams every ship's state 20 times a second over UDP (`COMBAT_UDP`, relayed by the host): position, velocity, heading, turn rate, hull, flux, hard flux, shield on and facing, phased, system active, overload, venting, hulk, retreating, which engines are firing, and which weapons are firing at what angle. Also its combat speed (time multiplier) and whether it's paused.
- About 1.5 s into the battle, deploys every combat-ready ship of each joiner (not mothballed, not civilian, readiness 20%+), even beyond the battle's deployment limit (`jointBattleDeployAll`). The ship a joiner pilots always goes in. Before, allied ships only deployed if there was room, which is likely why a host who joined a friend's battle didn't show up.
- Gives the piloted ship to `RemotePilot`, a ship AI that flies it from the joiner's controls (`COMBAT_UDP` input packets, about 30 a second). Held keys: accelerate, back, turn, strafe, decelerate, fire. Counted toggles: shield, system, vent, fighters, autofire. Plus weapon group, target, and the mouse position (the selected group's weapons aim at it within their arcs). Without input for 1.5 s it falls back to the ship's own AI.

**Joiner's game:** when the leader's combat starts (`cstart`, with the map size), the join dialog starts a battle of its own (`MirrorCreation`, picked only for that one start): an empty field of the same size, with `JointCombat.Mirror`. That plugin:

- spawns each announced ship (its own ships on the player side, the leader's as allies, the enemy as enemies), with an AI that does nothing, and makes them unable to take damage;
- puts each ship where the stream says, predicted forward by its velocity and the leader's speed, with hull, flux, shields, overloads and hulks. Engines and systems fire with the same commands as on the leader's game, and weapons fire where the leader's fire. Shots fly and hit visually, but nothing is damaged; only the leader's game decides what happened;
- makes the piloted ship the player's ship (camera, HUD), blocks its local controls, and sends them to the leader instead: WASD to move, Q/E to strafe, X to decelerate, mouse to aim, left button to fire the selected group (1-7), right button for shields, F system, V vent, Z fighters, T autofire, R to target the enemy nearest the mouse;
- follows the leader's combat speed and pause. A speed-up mod on the leader shows at the same speed on the joiner's game, and one on the joiner's game is cancelled out;
- closes when the leader's combat ends (`cend`), when the result arrives, or after 20 s without a packet.

Without the view (`jointBattleView: false`, or if it can't open) the joiner gets the report and retreat order from 0.0.25.

Known limits of the view: fighters and missiles on the joiner's game are its own (launched and fired locally, cosmetic); weapons that aren't firing keep their own aim; phase cloaks aren't shown; piloting has the network delay of a round trip; keys are Starsector's defaults, not your own bindings.

### Both players on one fleet

When you reach a fleet another player is already dealing with, you're no longer only told to wait: **Offer to join their battle** sends a join request (`join` with battle 0, "whatever you're fighting"). That covers both a fleet from the world you follow (the owner's refusal now carries the holder's id) and one from your own world that a follower holds. The leader takes it if they're still in the battle dialog and combat hasn't started.

### More of the world shared

- **NPC fleet details:** `NpcInfo.extra` carries each ship's hull, readiness (both to 5%) and mothballing, and the commander's name, portrait, rank and post. Followers apply them to stand-ins and their own copies; it's re-sent when it changes.
- **Objects already there:** an owner with followers sends everything rebuildable around it (debris, wrecks, pods, objectives, stable locations; within 8,000 units in hyperspace) when followers arrive and every 20 s. Followers add what they're missing. Before, only changes were shared, so a derelict that existed before a friend arrived never reached them.

### First test fixes (0.0.32)

- **Crash on the leader** ("Ship ... is being controlled by an AI that is assigned to something else"). The remote pilot called the ship's previous AI whenever the joiner's controls weren't arriving, which the game forbids once an AI has been replaced. Now the leader swaps the ship between the remote pilot (while controls arrive) and a fresh default AI (`resetDefaultAI`, while they don't), and says so in the combat log.
- **Joiners' ships never reaching combat.** The fleet dialog builds each side's combined fleet when it opens (`genCombined`), and the battle is fought with those. A fleet joined later was in the battle but not in the combined fleet. Now a join rebuilds them (and the battle's snapshots, before the first engagement).
- **"Scuttled" ships in the view.** New fleet members start at no readiness, so the view's ships malfunctioned. They now start at full readiness, and the stream carries each ship's readiness.
- **Blank battlefield in the view.** It now uses the backdrop of the place you're in (and hyperspace mode there).
- **Live updates for the leader.** The dialog says when each nearby player is asked, when they've seen the call and are deciding, when they're bringing their fleet in, when they've joined (also as a message on the map), when they decline or are busy, and when there's been no answer for 30 s. In combat, the message log shows each joiner arriving, taking the helm of their ship, and losing their connection.

### Joining once the fighting has begun (0.0.33)

Testing 0.0.32 showed that changing the campaign battle while it's being set up (adding the joiner's fleet with `battle.join`, then rebuilding the sides with `genCombined`) confuses it: duplicate mothballed ships, enemies that never deployed, enemies shown as the joiner's allies. So the campaign battle is no longer touched at all.

- **Nobody is pulled in.** The leader no longer asks nearby players. While the leader is in a battle, every other player is told about it every 2 s (`fight`: battle id, enemy name, and `live` once combat has begun; `fightover` when it ends). A battle not heard about for 7 s counts as over.
- **Joining is from the map.** Click the fleet being fought (it's locked: "Join their battle"), or the leader's own fleet, which opens the join dialog instead of a hail while they're in a battle. The dialog only offers **Join** while combat is running; before that it says to wait, and it updates by itself when combat starts or ends. Opening it tells the leader (`seen`): in the dialog, "X wants to join your battle", and in combat, "X is getting ready to join your battle".
- **Joiners arrive as reinforcements.** `JointCombatHook`, registered in `data/config/settings.json` (`plugins`), runs in every combat and starts `JointCombat.Leader` when it's our campaign battle during a session (not simulations, missions or our own view of a friend's battle). A `join` that arrives before combat gets `notyet`. During combat, the joiner's exact fleet is rebuilt in a fleet of its own that's outside any location and any battle, and its combat-ready ships (always including the piloted one) are spawned with `spawnFleetMember` at the leader's edge of the map as allies. The game leaves members with no source fleet out of the battle's outcome (`FleetEncounterContext.clearNoSourceMembers`), so the leader's battle and loot are unaffected.
- **The leader is told in combat.** The message log says "X joins your battle with N ships, flying Y themselves", with the radio sound.
- **The joiner sees the battle as it is.** On join, the leader sends `cstart` and every ship already in the fight; the view opens with them. Wrecks (owner 100) are no longer shown, which put them on the player side.
- **Results per engagement.** Each joiner ship's state, hull and readiness are kept from the status updates (every second, and when combat ends). When combat ends, or at the next campaign frame if it ended without the plugin seeing it, each joiner gets the result: destroyed and disabled ships are lost; the rest take their last hull and readiness; ships that never deployed are unchanged. A joiner who leaves the game mid-fight has their ships ordered to retreat.
- `PROTOCOL_VERSION` 14: builds with the old join messages won't connect.

### Waiting for the leader to deploy, and no duplicates (0.0.34)

From testing 0.0.33: joining while the leader was still on the deployment screen gave duplicate AI copies of the joiner's ships, on the leader's game and in the joiner's view, and enemies sometimes never appeared in the view.

- **Joiners wait for the leader's ships.** The leader's combat is `ready` once combat time has passed 1 s (it doesn't run while the deployment screen is open) and a ship of the leader's side that isn't a joiner's is on the field (or after 30 s regardless). `fight` carries `ready`. A `join` before then is queued and answered `wait` ("still deploying, your ships go in as soon as theirs are out"), and let in when the leader is ready. The join dialog shows the three stages: not fighting yet, deploying, fighting.
- **Nothing in the leader's battle dialog.** The "X wants to join" line before combat is gone; the leader only hears about joiners in combat ("getting ready to join", "waiting to join", "joins your battle").
- **Each joiner ship once.** Every joiner member is spawned at most once and taken out of reserves straight away. Twice a second the leader's guard removes a second live copy of any joiner ship (keeping the piloted one), any ship of a player's stand-in fleet (which must never be in a battle), and any of those waiting in reserve where the game could deploy them again.
- **The view only shows the leader's battle.** It removes any ship it didn't make itself (wrecks' pieces aside) and keeps both reserves empty.
- **Missing ships are asked for again.** Ships the stream mentions that the view doesn't have (an announcement lost, or a ship that couldn't be made) are asked for (`cwho`, up to 3 times each), and the leader announces them again. Ships the view can't build or place are logged with what's missing.
- `PROTOCOL_VERSION` 15.

### The joiner catches up first, then their ships come in (0.0.35)

From testing 0.0.34: the joiner's ships were already in the battle as AI copies before the joiner was in it, the view showed the enemy as allies, and most ships in it looked scuttled.

- **Enemies as allies in the view:** a newly built fleet member is on the player's side (owner 0), and the view only chose the fleet manager. The view now sets each member's side and ally flag before spawning it, and the ship's afterwards.
- **"Scuttled" ships:** the joiner's own game could start the leader's combat logic inside the view (`JointCombatHook` only checked for an open view, which may not be set yet on its first frame). That logic reads the same combat datagrams as the view, so most of the leader's updates never reached the view's ships. Now `viewOpening` is set before the view's battle starts, and the hook never leads a combat while a view is opening or open.
- **Ships in only after the joiner has caught up.** Joining no longer puts anything into the battle. The leader sends the view everything (`cstart`, every ship) and waits. The view says it's ready (`cdeploy`) once every ship it was told about is placed from the stream (at least 1.5 s after it opens, at most 8 s). Only then does the leader spawn the joiner's ships ("X joins your battle with N ships"). Without a view, `cdeploy` is sent on joining. If it never comes, the leader brings them in after 25 s.
- **No stand-in fleet in a campaign battle.** If a player's stand-in fleet is ever in a battle on another game, it's taken out straight away (`BattleAPI.leave`), instead of waiting for the battle to end.
- `PROTOCOL_VERSION` 16.

### Players' ships are tagged, not AI allies (0.0.35)

- Every ship a joiner brings in carries their player id (`JointCombat.PLAYER_TAG` in the ship's custom data). Everything about those ships follows from the tag, every frame on the leader's game:
  - **Not an AI ally.** They're on the leader's side with `isAlly` false, so the ally admiral AI never drives them, and the leader's tactical orders (assignments, waypoints, full retreat) reach them like the leader's own ships. They still use the game's ship AI, except the one the joiner pilots.
  - **Marked in the player's colour**: a soft glow under the hull, from a fixed palette by player id, so it's the same colour on every game. Their name floats over each ship as it arrives.
  - **Never taken over.** If the leader switches to one of them, they're put back on their own ship ("That ship is X's: they command it").
- `cship` carries whose ship each one is (`player`: a joiner's id, the leader's id for the leader's own ships, or -1). The joiner's view tags and marks other players' ships the same way, so the leader's ships glow in the leader's colour there.
- Still to come: commands from the joiner to their own ships. For now their ships take the leader's side's orders.

### The joiner deploys and commands their own ships (0.0.36)

From testing 0.0.35:
- The joiner had a deployment panel, but their ships came in by themselves anyway.
- The leader could command the joiner's ships as their own, and the colour marking didn't show.
- In the view every ship was unflyable, and the command map showed them all as mothballed, while combat showed readiness.

What changed:
- **The view's ships have a proper fleet record.** A member in no fleet has no readiness on its record (the command map reads it there, not the ship's combat readiness), so it shows as mothballed and can't be commanded or flown. Each view ship is now added to a view fleet (one per side and whose), its record's readiness is set from the leader's announcement (`cship` carries `cr`), and kept in step with the stream.
- **The joiner chooses what deploys.** The view keeps the joiner's real fleet in its reserves (and nothing else), so the deployment panel and the command map's Deploy list their own ships. A ship they deploy holds still in the view (damage-immune, controls blocked). The view sends `cdeploy` with its id and position. The leader spawns exactly that ship there, and announces it with `real` (the joiner's member id); the view adopts its held ship as that one instead of making another. Nothing else of the joiner's deploys. A view with nothing in reserve (no panel) falls back to bringing everything in.
- **Independent command.** On the leader's game the joiner's ships are allies again, so the leader can neither command nor fly them. The joiner commands them from the view's command map: every 0.5 s the view reads its task manager's assignment for each of their ships (type, and target ship or location) and sends any change (`corders`, and the full set every 3 s). The leader gives each order through the ally task manager (`createAssignment` on the target ship, an objective within 400 units, or a waypoint, then `giveAssignment`). It re-gives an order the ally AI replaced, at most every 3 s per ship. Ships the joiner hasn't ordered follow the ally AI. An order the joiner takes back comes off the ship on the leader's game too (`cancelDirectOrdersForMember2`); before, the ship kept it for the rest of the battle. Both sides log orders now: the joiner "our orders here, sent to the leader", the leader "<name>'s orders: ...", "gave <name>'s order X to <ship>" and "took back their order for <ship>". A full retreat in the view orders their ships out. The view has no battle objectives, so orders to capture them can't be given from it yet.
- **Transfer command.** Taking the helm of another of their ships in the view sends `cpilot`. The leader moves `RemotePilot` to that ship and gives the previous one its AI back.
- **Rings.** Each player's ships get a ring in their colour, drawn in world space (`renderInWorldCoords`), as well as the glow. The view rings the leader's ships and other joiners' ships, but not your own.
- `PROTOCOL_VERSION` 17.

### What the joiner sees, deploying, and stuck joins (0.0.37)

From testing 0.0.36: the leader's side worked well. In the joiner's view, ship systems, venting and most shots were missing, the joiner's fleet still deployed by itself, deploying from the panel made duplicates, a join could leave the joiner only able to hail the leader, and the joiner's own ships had no colour.

- **Every shot, not a sample.** A weapon is only "firing" for a moment per shot, so sampling that 20 times a second missed most shots. The leader now counts each new projectile and missile per weapon (`DamagingProjectileAPI.getWeapon`) and sends the count since the last update. The view spawns exactly that many from the weapon (`spawnProjectile`), at the leader's angle. Beams still fire for as long as the leader's do. The view's ships hold fire otherwise, so their autofire adds nothing of its own.
- **Systems, phase cloaks, venting** are set directly from the leader's state (`forceState` to the same system state, `setPhased`, `ventFlux`). Commands could be refused on the view's ships. The state now carries each ship's system and cloak state (one byte each).
- **No whole-fleet fallback in the view.** If the view's deployment list doesn't have the joiner's ships when it has caught up, they're added to it (`addToReserves`), instead of everything being brought in for them. That fallback was the "AI deploy". A ship deployed from the panel that's already in the leader's battle is removed at once. That was the duplicate. Ships already in the battle are kept out of the deployment list.
- **The view doesn't unpause under its own dialog** (the deployment panel), only with the leader.
- **Stuck joins.** A join that hears nothing from its leader for 30 s (and has no view open) is over. Before, a battle that ended without a result reaching the joiner (for example, if another fleet pulled them away) left them marked as in it, and clicking the leader only offered a hail.
- **Colours on the joiner's game too:** the view rings and marks every player's ships, its own included, so both games show the same colours.
- The leader's log says how each joiner's ships came in (`deploys N ship(s) from their view`, or `nothing to deploy from`).
- **Only the joiner deploys their ships (rechecked).** There was still a whole-fleet deploy in two places while the view was on: when the view caught up with nothing in its deployment list, and when the view couldn't open because the join dialog was gone. Both are gone; the whole-fleet deploy is only for `jointBattleView: false`. The view also recognises its own ships when the battle lists copies of them (same hull and name), instead of removing them as strays, so deploying from the panel works either way. On the leader's game, the joiner's ships spawn in one place, from either a deploy from the view or the no-view whole fleet. Every spawn is logged with why and where (a short stack), as is every deploy the view sees (combat time, and whether a dialog was open).
- **Autopilot:** with autopilot on in the view, input packets say so (`K_AUTO`), and the leader gives that ship its own AI until it's off.
- **Selected weapon group:** the piloted ship in the view picks its weapon group itself (that one command isn't blocked), so the selection shows, and that group is what's sent.
- `PROTOCOL_VERSION` 18 (the state datagram changed).

### Piloting and orders (0.0.38)

From testing 0.0.37: deploying, markings and duplicates were fixed, but the joiner couldn't fly their ship at all, and a game crashed ("Cannot invoke ReadableVector2f.getX() because src is null") a while after the joiner started giving orders.

- **Piloting:** the game shows the view's flown ship as on autopilot from the start, because it has the view's do-nothing AI. 0.0.37 sent that as the player turning autopilot on, so the leader kept the ship on its AI. Now autopilot only counts once it has been off: turning it off and on again is the player's choice. When the flown ship changes, the old one gets the do-nothing AI back.
- **Orders, hardened** (the crash's stack trace wasn't available yet):
  - Each order is only passed on with a target that fits it: a live ship in play for ship orders (intercept, engage, harass, strike, escorts), an objective within 400 units for objective orders (capture, control, assault), and an objective or a spot for the rest (defend, avoid, recon, rallies). Other orders aren't passed on.
  - An order is made once per ship and given again when the ally AI replaces it, instead of a new assignment and waypoint every 3 s.
  - Target positions are copied, never shared.
- **The view removes ships cleanly** (out of its side's deployed list too), so no order or AI in it is left pointing at a ship that's gone. Shots are never spawned from a missing fire point.
- `PROTOCOL_VERSION` 19.

### Orders on arrival, autopilot, and the view's pause (0.0.39)

From testing 0.0.38: commanding works, but the crash came back when ordering ships that hadn't finished arriving. Autopilot was unreliable: an order to the flown ship put it on autopilot for good. The joiner couldn't transfer command, because the view kept itself paused while the command map was open.

- **No orders mid-arrival.** A ship flying in from the edge after deploying has its travel drive on (`ShipAPI.getTravelDrive`). The leader gives no order to such a ship, nor one that targets it, until it has arrived. The view sends orders only for ships that are settled (updated from the stream, at least 2 s old). In the view, a ship the joiner deploys has its travel drive switched off straight away (`turnOffTravelDrive`): the leader's game is what moves it in.
- **Autopilot:** flying the ship yourself (any move or fire key) takes it off autopilot, as in the game (`shipControlsTurnOffAutopilot`). The game's own switch can't see our controls, since they're blocked locally and sent to the leader. It stays off until autopilot is switched off and on again. Giving your own ship an order still puts it on autopilot to carry the order out, and pressing a control takes it back.
- **The view runs unpaused.** It's only paused under the deployment panel (`CombatUIAPI.isShowingDeploymentDialog`). It's unpaused under the command map (so transferring command works) and otherwise, and left alone under other menus. When the leader pauses, the view runs at 2% speed with every ship held where the leader's paused battle has it, instead of pausing.
- `PROTOCOL_VERSION` 20.

## 21. One shared world (0.1.1)

From testing 0.0.39: autopilot behaves. Transfer command turned the joiner into a stuck command shuttle, and a crash still happened with nobody doing anything. Both are fixed, along with a batch of world-state work.

### Battle view fixes

- **The crash** ("Cannot invoke ReadableVector2f.getX() because src is null") was in the battle view, inside a ship system: `Ship.advance` → `systems.<displacer>.systemActivated` → `Vector2f.set(null)`. The view switches systems on directly (`forceState`) to mirror the leader. A teleport system (Phase Skimmer, displacer, phase teleporter: types `DISPLACER` and `TELEPORTER`) jumps to a spot that only the game's own "use system" sets, so it was still null. The view now only switches on systems that change the ship's own stats or engines (`STAT_MOD`, `ENGINE_MOD`, `PHASE_CLOAK`, `SHIELD_MOD`, `AMMO_RELOAD`, `FAST_RELOAD`, from the system's spec JSON). Teleports, drones, weapon and EMP systems aren't switched on; the stream moves those ships anyway. It's logged once per system. Any Wolf or Afflictor in the fight could set it off, which fits "crashed while doing nothing".
- **Transfer command:** the game flies you to the new ship in a command shuttle, a ship of its own. The view removed it as "a ship the battle view didn't make" (log: `removing ... shuttlepod`), leaving camera and controls on a ship that no longer existed. Shuttles are now left alone and can't be hurt. While you're in one, your old ship flies on its AI on the leader's game; when the shuttle lands, the controls move to the new ship as before. The leader doesn't announce its own command shuttle to views.
- **Which systems the view switches on, audited.** Beyond the type check, a system's script must be the game's own (`com.fs.starfarer.api.impl.combat`, or the self-contained ones in `data/shipsystems/scripts`). It also must not be one that acts on a target, the mouse or the AI's chosen spot, or that spawns things: acausal disruptor, drone strike, entropy amplifier, interdictor array, mine strike (and its station version), mote control, and the Dweller and Threat systems (convulsive lunge, darkened gaze, tenebrous expulsion, energy lash, extraction protocol, fragment volley, incursion mode, construction swarm). Convulsive lunge does `new Vector2f(ship.getMouseTarget())` with no check: the displacer crash again. Mods' system scripts can't be checked, so they're shown without being switched on; their ships still move with the stream.
- **Thrusters on the ship you fly.** The view blocked every command on it, including movement, and only hinted "accelerating", so its turning, strafing and braking jets never showed. Movement commands now go through on the view (they only light the engines; the stream still decides where the ship is), along with picking a weapon group. Weapons, shields, systems and venting stay blocked. The leader's engine state is also given to it, for autopilot and the moment you're in the command shuttle.
- **The leader follows the ship the controls are for.** Control datagrams always carried the flown ship's id. The leader now switches the joiner's helm to that ship too, not only on the `cpilot` message (TCP, through the host), so a transfer of command takes effect with the first control packet. Autopilot packets don't move the helm.
- **Spots for flown ships' systems.** On the leader, the joiner's flown ship has its mouse target and the AI's `SYSTEM_TARGET_COORDS` kept at the joiner's mouse. Teleports, mine strikes and the like then go where the joiner aims, and never read an empty spot.
- **Transfer command, checked against the game.** `CombatState.setPlayerShip` gives the old ship back the AI it had before you flew it (the view's do-nothing AI) and clears the new ship's while you fly it. The command shuttle keeps no AI record. When you have no ship at all, the engine shows a stand-in "Command Shuttle" (`shuttlepod_xfer`, `getFakePlayerShip`): that's the shuttle interface seen when the view deleted the real transfer shuttle.
- **Comparison checks:** a wreck is side 100 on every game, so wrecks' sides aren't reported as differences any more (0.0.38's "side 100, leader says 1" lines were that).
- **The view's do-nothing AI stays on.** The game gives the old flagship a real AI when command is transferred. A real AI in the view fights and uses systems by itself. Four times a second, any view ship other than the one you fly whose AI isn't ours gets it back (logged).

### Time

- **The world waits while nobody is on the map** (`holdWhileEveryoneBusy`). After each joint battle the log said "caught up 13-24 days": the shared clock ran on through the whole battle, then everyone's date jumped, with nothing simulated meanwhile. The host's network thread now holds the clock (`SharedClock.setIdle`, flag `IDLE` in `CLOCK`) while no player is on the campaign map. A player's map, or map while paused, counts as on it; dialogs, menus and battles don't. The check runs on the network thread because the campaign doesn't run during battles; a position more than 3 s old counts as not on the map. The host's own map frames clear it at once.
- **Anyone can fast-forward** (`friendsCanFastForward`). A friend holding fast-forward sends `FAST_REQUEST` (on, their `campaignSpeedupMult`), repeated every second. The host's shared clock then runs fast (`fastBy` in `CLOCK`), so every friend's speed-up cap lifts. The host's own fast-forward flag can only be set by its key: `CampaignState.fastForward` is private and re-read from the keyboard every frame. So while a friend fast-forwards and the host doesn't, the host's game gives its own fleet and the NPC fleets around it the extra time itself (`NpcSync.boostLocalFleets`, in 0.1 s steps, at most 1 s per frame). The date and the planets step forward in 6-hour pieces. Everyone is told who is fast-forwarding.

### Session rules (`SessionGuard`)

- **Waiting for the host** (`waitForHost`): a friend's world that has joined (or tried to) stays paused while not connected, and retries every 6 s. Loading before the host, or the host's game restarting, never lets that copy run on alone. F8 has "Stop waiting".
- **The host ends the session** (`endWhenHostLeaves`): a BYE "The host stopped hosting". A host whose world hasn't run a frame (campaign, battle or battle view) for 90 s (back at the main menu, say) stops hosting by itself, so its port closes and nobody can join a session with no world behind it; loading the world again hosts again. Friends' characters are saved and their world saved, then a dialog takes them to the main menu (or lets them stay offline). From 0.1.31 the host's main menu ends it at once, and so does the host's game closing (section 40). A lost connection that times out is still waited out.
- **Saving together** (`saveWithHost`): the host's `beforeGameSave` sends `HOST_ORDER {"k":"save"}`; friends save on their next map frame (from input handling, like `HostSaver`). A friend's every save also saves their character for that world (section 22).
- **Waiting for everyone** (`waitForAllPlayers`, off by default): the host's save remembers who was playing (`$multisector_lastPlayers`). After loading, the clock holds for each of them, using the joining hold, so it ends when they connect or when someone unpauses.
- **Another world loaded:** a session started in one world ends when a different world (seed) loads. Reloading the same world while hosting tells friends their copy is now ahead and to download again (asked again at every reload from 0.1.31, and the shared date restarts from the loaded save: section 40).

### World state (`WorldState`, on the world-event channel)

| What | Who sends | How it's applied |
|---|---|---|
| Raids, disruptions, bombardments (`ColonyPlayerHostileActListener`) | The player who did it, once the dialog closes | Disrupted industries (longer only), unrest (`RecentUnrest`, more only), raid timestamp, raid-defender bonus, pollution, size reduction, or decivilization. Deferred while the receiver is docked there. |
| Surveys, `$ruinsExplored`, `$explored`, `$siteExplored`, `$defenderFleetDefeated`, `$hasDefenders` false | Whoever's there (scanned every 2 s, arriving only takes stock) | Raised to match (`Misc.setFullySurveyed`/`setPreliminarySurveyed`), never lowered |
| Relations between NPC factions | Host, every 5 s on change, every 60 s regardless | Pairs involving the player faction are skipped: reputation stays per player |
| System bounties (`SystemBountyIntel`, not commerce-mode) | Host, every 10 s on change | Missing ones are posted, extras of the friend's own game ended (usually before they're shown), elapsed time and duration matched. Payments stay per player. |
| Person bounties (`PersonBountyIntel`, from 0.1.22) | Host, every 10 s on change | See section 36: the friend's game posts none of its own and builds the host's, same captain and fleet. The first to win is paid. |

Not shared yet: NPC factions' own raids, expeditions and invasions (except on player colonies, sections 33 and 34); pirate and Pathers bases; market ownership.

### Markets

Ship and item stock already came from the host on docking. Now, after any trade at a shared submarket (the host's own, or a friend's), the host sends the new stock to every player docked at that market (`FleetState.dockedAt`), at most twice a second. Stock that arrives while the trade screen is open is applied when it closes, instead of being dropped. A ship someone just bought can no longer still be for sale on another player's screen.

### Players together

- **Escort:** clicking another player's fleet now offers Hail or Escort. Escorting flies a little behind their fleet with no dialog on either side. It clears any plotted course, follows through the jump point nearest where they were last seen, and ends when you set another course or they leave.
- **Fleets in menus** (`keepMovingInMenus`, F8 switch): in the cargo, refit, character or map screen (not dialogs), your fleet keeps flying its course at the shared clock's speed, instead of freezing while the world goes on. Off: it stays put.
- **Respawn:** losing every ship opens MultiSector's respawn (`CampaignPlugin.pickRespawnPlugin`) when someone else is playing (later: in any world you joined, even while reconnecting, choosing the closest player's system, a faction's system or your colony; see section 36's fixes). It was the game's new start (a Wayfarer and a Kite, crew, supplies, fuel; credits, officers and mission items kept, other cargo lost), placed next to the player you pick or at the nearest friendly port. Later it became a Hound and a Kite, with the lost ships and cargo sold back by the Recovery Corp (section 36's fixes).

### NPC battles

A battle between NPC fleets in the world you follow can now be joined (`joinNpcBattles`). The owner's claim answers with the whole battle: every fleet in it is held and described (handle, side, exact ships). The follower rebuilds each, puts them into a local battle (`FactoryAPI.createBattle`, then `join`), and the normal fleet dialog's "join the battle" takes over. When the dialog closes, each fleet's losses go back separately, and the local battle is left. The owner's battle goes on with what's left. Battles with a player or stand-in in them, or with a fleet the owner doesn't publish, are refused as before.

### Nexerelin

- Taking over a held NPC fleet opened the game's own `FleetInteractionDialogPluginImpl`, but Nexerelin replaces that dialog for every fleet (`NexFleetInteractionDialogPluginImpl`, `MOD_GENERAL`). With Nexerelin enabled, its dialog is now loaded by name, so there's no compile dependency.
- Faction relations (its diplomacy) follow the host. Its invasions, market transfers and alliances still run separately on each game.
- The Nexerelin in this install is 0.10.4c for 0.95.1a and won't load on 0.98.5a; it needs a 0.98 build.

### Launcher

- **Host and launch:** starts sharing the save, makes it the newest (so the main menu's Continue loads it), and starts the game. **Join and launch:** check, download, start.
- **Update MultiSector:** fetches a release zip from this repo's GitHub releases (the newest, or the host's build when the check finds a mismatch, `LobbyClient.VersionMismatch`). It's unpacked to `mods/MultiSector.update`. A script waits for the launcher to exit, mirrors it over the mod (keeping `multisector.json`) and reopens the launcher. It refuses while Starsector runs or while hosting.
- The last hosted save is remembered.

`PROTOCOL_VERSION` 21 (`CLOCK` gained `fastBy`; new `FAST_REQUEST` and `HOST_ORDER`).

## 22. Joining without friction (0.1.1)

The aim: a friend opens the launcher, clicks one button, clicks Continue, and plays. Every step that used to need knowing something (which mods, which character, whether the host is ready, whether the copy is current) is now handled or explained where it happens.

### Before the game starts (launcher)

- **Mods follow the host.** Join and launch compares the friend's enabled mods with the host's. If they differ and every one of the host's is installed, it switches Starsector's `mods/enabled_mods.json` to exactly the host's list (plus MultiSector). The friend's own list is kept the first time in `enabled_mods.json.multisector-backup`, and **Put my mods back** restores it. If a mod isn't installed, it stops and names it rather than starting a game whose save won't load. It won't change the list while Starsector runs, since the game only reads it at start. **Use the host's mods** does the switch alone.
- **MultiSector is always ticked.** Launching from the launcher ticks MultiSector in the game's mod list if it isn't.
- **Is the host ready?** `LOBBY_INFO` ends with a byte saying whether the host's game is in the world and hosting (its launcher tries the game port on loopback). The friend's launcher then also tries that port across the network. It says "in the world and hosting", "not hosting yet (download now; your game waits for theirs)", or "hosting, but this PC can't reach it" with the firewall fix to ask for.
- **The host's firewall.** The Host tab reads Windows Firewall through PowerShell's firewall commands, which need no admin rights and don't depend on the Windows language. It accepts MultiSector's port rules, or allow rules for the game's `java.exe` and `javaw.exe` on public networks (what clicking Allow on Windows' prompt makes; Hamachi is usually public), and flags any block rule for them, since a block beats an allow. If friends would be blocked, **Open it for friends** runs `tools/firewall.cmd`, which asks for admin, and checks again.
- **Mismatched builds** show on the host's launcher too ("Febl has 0.0.39 and you have 0.1.1").
- **Any save, any build.** A save doesn't need making again for a new MultiSector build. The game doesn't check a mod's version when loading: `descriptor.xml` only records it, and rewrites it on the next save. MultiSector keeps almost nothing in a save, just its ability-bar button (`MultiplayerAbility`, unchanged since it was added) and a few string flags. A save never played with MultiSector gets it when it loads. The Host tab shows which version last saved each one.
- **Updating mid-session.** Update MultiSector works while Starsector runs: it downloads and stages first, asks you to save and quit, and swaps the mod once the game has closed. It then carries on with what you were doing: hosting the same save (Host and launch), or joining the same host (Join and launch). It's kept in the launcher's prefs (`resume`, ignored after 20 minutes). A friend's launcher that's waiting for the host notices when they come back on another build, and offers that build; once updated, it joins by itself.

### Coming back as yourself (character)

- Your character in a shared world is saved by MultiSector to its own file per world (`multisector_world_<seed>.json` in `saves/common`): at every save while connected, and when you leave. Your hand-made export (F8, Export character) is never overwritten by play.
- When a fresh download of a world you've played in loads, you come straight back as that character ("Welcome back"), with no chooser (`GamePrefs.autoCharacter`, on by default; the chooser has a checkbox and F8 a switch). A new world, or no saved character, opens the chooser, which now offers "Continue as <name>" first, then your export, then a new character.

### Always the host's current world (fresh copies)

- **World ids.** Each load of a world gets a random id. A hosting game writes it into every save it makes (`$multisector_epoch`), so the copy a friend downloads says which load of the host's world it came from. Friends' saves never change it. As a friend joins, the host sends its current id (`HOST_ORDER {"k":"epoch"}`), and again if it loads its world again while hosting.
- **A copy that doesn't match** (the host loaded a save since, or it's a copy from an earlier session) opens "This copy of the world isn't the host's any more": **Get a fresh copy** or **Play on in this copy**. Copies from before world ids can't tell, and are left alone.
- **Getting a fresh copy:** your character is saved, you leave the session and go to the main menu without saving the old copy, and the game asks the launcher for the world (`saves/common/multisector_rejoin.json`). The launcher polls for that every 2 s, downloads the host's world (a fresh save, with the usual hold), and says "click Continue". On load you come back as yourself (above) and join. F8 has **Get a fresh copy** at any time while connected.
- **When the host ends the session,** "Return to the main menu" also asks the launcher to wait for them. Every 10 s it checks whether their game is in the world and hosting again, then downloads it. It gives up after an hour or on **Stop waiting for the host**. A request more than 30 minutes old is ignored.

### Host side

- **A world that closes stops hosting.** A host with no world frames for 90 s stops hosting (BYE to friends) instead of keeping a session open with no world, which a waiting friend's launcher would mistake for "hosting".
- **Reconnects replace the old connection.** A player connecting again under the same name from the same address (after a drop) replaces their old connection at once. That connection's cleanup still frees their locks and battles, but doesn't announce a leave. Before, the old one lingered as a ghost player until it timed out (15 s).

## 23. First 0.1 test round (0.1.2)

From testing 0.1.1: the joiner can transfer command normally now. Problems found:

- **The joiner's weapons stopped answering** (no manual fire, autofire toggle doing nothing) after autopilot or a transfer of command. While the AI flew the ship on the leader's game (autopilot, or as an ally before the transfer), it could leave the ship holding fire and its groups on autofire. Our pilot never undid either. `TOGGLE_AUTOFIRE` is also only carried out for the game's own player ship. Now the leader's pilot:
  - keeps, per ship, which groups the joiner wants on autofire: the loadout's own settings at first (`WeaponGroupSpec.isAutofireOnByDefault`), kept across autopilot and AI swaps;
  - toggles the group itself on T;
  - takes the selected group off autofire while the joiner holds fire, so it fires where they aim;
  - clears hold-fire every frame.

  The stream carries each ship's autofire groups (a byte, first 8 groups), and the joiner's own flown ship shows them in its HUD.
- **Moving in menus** only flew toward the spot the fleet was heading for when the menu opened. A course plotted on the map screen is followed by the game's autopilot, which only runs on the map. It's now followed step by step (`CampaignUIAPI.getNextStepForCourse` on the course target); jump points wait for the map. Escorting also goes on in menus, without taking jumps. It's still on by default (`keepMovingInMenus`).
- **Saves come from the host.** A friend's game doesn't autosave while connected: the game's `autosaveFeatureEnabled` setting, which it reads at every autosave check, is turned off and put back afterwards. Manual saves can't be blocked, so a friend's own save sends `SAVE_REQUEST`. The host saves the world on its next map frame, which, as always, tells every friend to save; the one who just saved skips it (within 90 s). Saves the host asks for never ask back.
- **Fast-forward for everyone.** A friend who isn't fast-forwarding while someone else is now gets what the host gets: their own fleet and their own world's fleets around them move the extra time (`NpcSync.boostLocalFleets`), and the date steps along quietly. The players panel's title shows "<name> is fast-forwarding (xN)" on every game but theirs, the host's included. The pop-up when someone starts no longer tells friends to fast-forward too.
- **Loading an autosave mid-session:** a friend loading one of their own saves keeps the host's world id, since their copy came from the host's current load. So nobody is prompted, and the date, fleets and objects catch up from the host. Only the host loading a save gives friends a new world id and the fresh-copy prompt.
- `PROTOCOL_VERSION` 22.

## 24. Second 0.1 test round (0.1.3)

From testing 0.1.2. Weapons now keep working through autopilot and transfers. Found:

- **The joiner's controls were hard-wired, and some were wrong.** The view read W/A/S/D/Q/E, X for decelerate, T for autofire and nothing for the strafe key. The game's own bindings (read from its settings) are: decelerate C (X is hold fire), autofire Ctrl+1-7 for each group (T is something else), and Shift held turns the ship to the mouse with A/D strafing. Now:
  - movement is read off the flown ship's own engines (`ShipEngineControllerAPI`), which show what the game made of the joiner's keys with their bindings, strafe mode included. The stream's engine commands are no longer given to that ship. If the engines never answer while keys are held (some mod in the way), the default keys are read instead, and the log says so;
  - the strafe key (`SHIP_STRAFE_KEY`, toggle or hold per `isStrafeKeyAToggle`) sends `K_FACE`, and the leader turns the real ship to the mouse itself, with its real facing, braking in time to stop on it;
  - autofire and hold fire are the game's own on the joiner's ship (`TOGGLE_AUTOFIRE`, `HOLD_FIRE` allowed locally). Each input carries the groups on autofire (a byte) and hold fire; the leader sets them on the real ship. A ship taken over starts with its loadout's autofire groups;
  - system, vent, fighters and target keys come from the joiner's bindings (`getControlStringForEnumName`, parsed; defaults if it names something else). The log lists them.
- **Autopilot was backwards.** `CombatEngineAPI.isUIAutopilotOn()` returns the opposite of the game's autopilot setting (it's `!CombatState.isAutopilotOn()`). With autopilot off, the view asked the leader for autopilot; with it on, it sent manual controls. The 0.0.x workaround ("autopilot at start doesn't count") only hid it. Now autopilot is exactly the game's switch, read the right way round; the game itself turns it off when you steer (`shipControlsTurnOffAutopilot`).
- **Missile ammo never went down in the view.** View shots are spawned projectiles, which use no ammo. The stream carries each ammo weapon's count when it changes, and all of them every tenth update for each ship (a datagram can be lost): a count byte, then index and ammo for each.
- **NPC battles:** the second player's controls were the same hard-wired keys; covered above.
- **Fast-forward is the host's** (`friendsCanFastForward` now off by default). A friend who wasn't holding fast-forward got the boost on their own fleets (in chunks) and a date that snapped forward 3 hours at a time, moving every orbit in the sector (27,000 with Nexerelin, about 8 ms each time): jumpy fleets, jumping planets and a date skipping ahead. Now a friend's date follows the host's in a small step every frame. Only the orbits where they are turn with it; the rest of the sector is owed that time and settled once a game day has built up, when fast-forward ends, or for one place as you arrive there (`ClockAccess.follow`, `payUp`, `settle`). Fleets copied from the host already predict at the host's speed. A friend holding fast-forward too runs at the host's speed natively. Everyone is told: the players panel shows "You're fast-forwarding" or "Febs is fast-forwarding (x3)" on a line of its own, the host gets a message (at most once a minute), friends a message saying to hold fast-forward too. A friend who presses fast-forward while the host isn't is told only the host can.
- **Campaign speed-up mods** (SpeedUp) write `campaignSpeedupMult`, the same setting a friend's cap uses; the cap is now kept every frame, so a friend can't run ahead with one.
- **Battle speed** stays the leader's: the joiner's view cancels any speed-up of its own (as before) and now says so when the joiner presses theirs. Both sides get a message when the leader's speed settles on a new one (slow motion from ship systems doesn't count). Battle speed never touches the campaign.
- **Recovering ships after a joint battle** (`JointSpoils`):
  - the joiner's own lost ships are held aside, prepared as the game prepares yours (d-mods, weapons and wings kept by the usual chances, `Misc.isShipRecoverable` for which need a story point) and offered on the game's own recovery screen (`showFleetMemberRecoveryDialog`) from the battle's dialog, or on the map if that's closed. Recovering uses `FleetEncounterContext.recoverShips`; officers and AI cores go back on their ships, and an AI core on a ship left behind goes back into the cargo;
  - the leader notes the enemy's disabled and destroyed ships as combat ends (exact copies, before its own recovery screen changes them). When the leader's dialog closes, the ones not in its fleet go to everyone who fought (`spoils`). Each joiner can recover them like any enemy ship;
  - held in memory only: a save before they're recovered or left doesn't keep them. Vanilla may also leave some unrecovered ships in space as derelicts, so one could be claimed twice.
- **Your character in each world** now also keeps AI cores commanding ships (`aiCore`, `unremovable` on a person; `aiCaptain` on a ship), your standing with every faction, and where your fleet was. Standing and position come back only into the same world (`sourceWorld`). Before, every fresh copy put you at the host's position with the host's reputation.
- **The Multiplayer window and the character chooser drew over themselves.** Each rebuild removed its scrolling section, but the game wraps that section in a scroll panel, and the wrapper stayed. Every rebuild (a player joining, a status change) left another copy underneath. Now the wrapper is removed (`Panels.remove`).
- **Found in the log:**
  - in hyperspace, hidden NPC fleets were parked far away, so the game took each route fleet for gone and spawned a new one near the player, which was hidden in turn (1,120 fleets in 14 seconds). In hyperspace they're now hidden where they are (nobody can detect them, they don't move), despawned ones are dropped, and at most 400 are hidden;
  - cargo pods with no cargo hold at all (from an earlier session) failed every scan, and the game's own pods dialog failed on them. They're faded away, and pods are never made without a hold.
- `PROTOCOL_VERSION` 23.

## 25. Third 0.1 test round (0.1.4)

From testing 0.1.3, most things work as intended. Found:

- **Menus fell behind the host's fast-forward.** A player in a menu (cargo, refit, character, intel, map screen) has their game paused, and only their fleet kept moving (`Escort`). The date stood still until the menu closed, then jumped; NPC fleets they own moved at normal speed (`NpcSync.keepWorldMoving`); and the host's own fleet in a menu always moved at normal speed. Also, a host who opened a menu while fast-forwarding left the shared clock fast until back on the map, so everyone else raced ahead while the host's game stood still. Now:
  - in a menu (not a dialog), everyone's date follows the shared clock in a small step each frame (`ClockAccess.follow`), host included: no catch-up jump when the menu closes. The rest of the sector's orbits are settled on the way back to the map;
  - your fleet in a menu, and the NPC fleets you own there, move at the world's current speed (fast-forward included);
  - off the map, the host's fast-forward stays on only while the fast-forward key (the game's binding, read directly) is still held, or the game's own toggle has it on. Pressing it in a menu doesn't start it.
  - Dialogs (docked, talking) are as before: the date catches up when they close, and `Docking` keeps you by the planet.
- **From the logs** (0.1.3, host side): no MultiSector warnings or errors. Leftover ships went to the joiner after both joint battles (6 and 2). Small things:
  - a new debris field reported a "change" every second for about 15 s while its density eased in, which every game does by itself; only quarter steps and being scavenged count now;
  - the leader's log said "controls stopped" both for autopilot and for a stalled connection; it now says which;
  - a save made with an older Nexerelin (`NexAlign`) fails to load under Nexerelin 0.12.3. That's Nexerelin's, not MultiSector's.

## 26. Players together, and the tools to fix things (0.1.5)

The first part of the "core" list: seeing and finding each other, talking, and the safety and testing tools.

- **Chat and pings** (`Social`): a new PLAYER_MSG channel, `CHANNEL_SOCIAL`, with `TO_ALL` (-1): the host relays a client's message to every other player and keeps a copy. Chat lines go to the game's message list in the sender's colour (in battles too: the combat plugins pump the channel), and the chat window (`ChatWindow`, Enter) keeps the last 60. Alt+click on the map sends a ping: drawn for 30 s on every game that's in that place, announced with its place to the rest.
- **Seeing players** (`PlayersHud.markers`): every other player in your location gets a ring in their colour, name and distance, and an arrow at the screen's edge when off screen. The players window (`PlayersWindow`, F6) lists all of them with where they are (`Social.describe`: place and nearest planet or jump point), and lays in a course (`SectorAPI.layInCourseFor` on their puppet, which exists in every location), starts or stops an escort, or pings their spot. Stealth against players can come later as an option.
- **Mods check:** on connecting, a friend asks the host (`modsreq`) for its enabled mods and versions, and is told which differ. The launcher's lobby info now ends with each enabled mod's version (`GameInstall.modVersions`, from `mod_info.json`: a string or {major, minor, patch}), and the join description names other versions before downloading.
- **Salvage locks** (`ObjectLocks`, `ObjectLockTable`): opening a derelict, debris field, cargo pods or anything tagged salvageable goes through a short dialog that claims it from the host (`CHANNEL_OBJECTS`), then hands over to the game's own dialog (`RuleBasedInteractionDialogPluginImpl`). Another player's claim says who has it. The table lives on the host's network thread, so claims are answered while the host is in a battle or menu; a claim ends when the dialog closes, the holder leaves, or after 15 minutes; no answer in 3 s means go ahead as before.
- **Recovery offers are kept in the save** (`JointSpoils.persist`/`restore`, sector persistent data), rebuilt on load with their d-mods, officers and AI cores, and offered on the map (offline too). A fresh copy of the host's save drops them when the friend's character is applied (they were the host's).
- **Logs shared automatically** (`launcher.LogShare`): a friend's launcher looks at `starsector.log` every 15 s and sends the filtered new part (MultiSector lines, warnings, errors, crashes with their stack traces) to the host's launcher (`HELLO_FOR_LOG`, `LOBBY_LOG`, deflated) every 5 minutes, at once on a crash (Fatal, CombatMain errors, out of memory), and when the game closes (30 s later, 0.1.61: the game shuts its window before it writes a fatal error, so the error comes in that same log, as a crash). The host keeps it and answers with its own new part. Both keep the newest 60 files in `Starsector/multisector_logs`.
- **Telling players apart:** besides their colour, each player has their own shape on the map (double ring, diamond, square, triangle, hexagon, star, by player id, the same on every game), drawn around their fleet, beside their edge-of-screen arrow, and on their pings ("Febl's ping"). The players window names each player's shape.
- **Leaving a joint battle at any point:** the join dialog's only option while joining or in a battle was "Order your ships to retreat", which left a joiner stuck when the battle hung (waiting for it to start, or cut off mid-join) until a timeout. It's now "Leave the battle": the leader takes them out of the queue or pulls their ships out, the view closes, the dialog closes, and the battle's result for their ships is still applied when it comes (from that leader, within 30 minutes).
- **Knocked-out weapons and engines show in the battle view:** each ship's update lists its disabled weapons and engines (EMP, damage; for good or for now), and the view disables and repairs them to match, so the joiner's HUD shows a missile rack that's out.
- **Enemies chase every player, not just the owner** (`PlayerAggro`). Other players' fleets are kept out of the game's own fleet AI on the owner's game (ignored, non-hostile), so an NPC fleet never starts a battle with a stand-in; the side effect was that in any place only the player whose NPC fleets are shown was ever chased. Now the owner's game decides for its fleets about each other player there, once a second: hostile by that player's own standing (each game sends its hostile factions, sensor profile and transponder every 20 s, `rep`), willing to fight (not a trader, not non-aggressive, not fleeing, at least 0.6 of their fleet points unless aggressive), and in sensor range (`getBaseSensorRangeToDetect` with their real profile). A fleet already after a closer owner is left to the game. A chasing fleet's AI is off while it steers straight for them; it gives up beyond 1.5 times the range, after 45 s, or if they dock, open a menu or leave; it then leaves that player alone for 30 s. Catching them sends `caught` (lock channel): their game opens the usual claim-and-encounter dialog with its copy of that fleet ("has caught up with your fleet"), as if they'd flown into it. No fleet is saved mid-chase.
- **Tests on our side** (scratchpad, not shipped): three separate sessions (host and two friends) check chat relay to and from the host, salvage claims (granted, refused while held, freed when the holder drops out), and the host's own claims; a launcher test checks the log exchange (a friend's crash at the host with its trace, the host's log back), the log filter, and mod version parsing.

## 27. Fourth 0.1 test round (0.1.6)

From testing 0.1.5 (three players). Log sharing worked: the host's launcher had both friends' logs every 5 minutes and when a game closed.

- **Joiners stuck in the battle view after it ended.** The view follows the leader's speed: paused, it crawls at 2% (so ships hold still), and it's paused under the deployment panel. Ending the battle asked the game for `endCombat(0.5f)` once and stopped the view's plugin, but the game ends a battle in game time, so at 2% that half second was about 25 real seconds, and under a pause it never came. Now the view keeps closing every frame until the game has ended it: our speed modifier off, unpaused, `endCombat` again every second (at once after 3 s).
- **Weapons firing by themselves in the view.** The view held fire only while none of the leader's beams were firing; then any of the joiner's autofire groups (now the game's own setting on the flown ship) fired real local shots. Every weapon not firing a beam on the leader's game is now held each frame (`setForceNoFireOneFrame`); the shots shown are only the leader's.
- **Joins that hung on "waiting for the battle to start".** The leader silently ignored a join from someone already on its joiner list (asked again after a lost answer, or after leaving with "Leave the battle" while the battle went on) and a second join from someone already queued; and a battle that ended while someone was queued never told them. Now every join gets an answer: "joined" again, "wait" again, or "failed" (you left this one; it goes on without you); the queue is told "nobattle" when the engagement ends. On the joiner's side, a join with no word at all for 15 s goes back to the join screen to try again. (The "retreat" option seen was from players still on 0.1.3 at the start of that session; 0.1.5 has "Leave the battle".)
- **Pings limited:** one every 2 seconds per player, at most 3 showing per player (the oldest goes); every game holds the sender to it.
- **Players and pings on the sector map** (`PlayersIntel`): each other player is an intel entry on their fleet, and each ping one on its spot, with an icon in their colour and shape (`graphics/multisector/player_N.png`, `ping_N.png`, loaded at startup), important so they show on the map, under the "Players" tag. They come off before every save and go back next frame.

## 28. Your own mark (0.1.7)

- **Choose your colour and shape** (`Marks`): the players window (F6) has "Colour: ... (next)" and "Shape: ... (next)": ten colours (cyan, pink, orange, violet, yellow, mint, red, white, green, blue) and six shapes. The choice is kept on your PC (`GamePrefs`: markColor, markShape) and sent to everyone (`mark` on the social channel) when it changes and every 30 s, so a player who joins later gets it too. Until someone chooses, their player number picks one, as before. Everything that marks a player uses it: map rings and shapes, edge arrows, pings, chat names, battle rings (`JointCombat.colorOf`), and the sector map icons (`graphics/multisector/player_<shape>_<colour>.png` and `ping_...`, 120 icons, loaded at startup). Two players can pick the same mark; nothing stops it.

## 29. Fifth 0.1 test round (0.1.8)

From testing 0.1.7 with three players.

- **Players on the system and hyperspace maps** (`MapMarks`): those maps show only your own fleet (the intel icons show on the sector map). Each other player now has a marker entity that follows their fleet: our own types in `data/config/custom_entities.json` (`multisector_mark_<shape>_<colour>`, `multisector_pingmark_...`: shown on the map with icon and name, not in space), with their name, so the map shows them in their mark wherever you look. Pings get one too for their 30 s. The map tints entity icons with the faction's colour, so the markers are independent's (grey 150) and their icons (`map_player_*`, `map_ping_*`) are brightened to come out in the player's colour. They come off before every save.
- **Clicking anyone in a battle joins that battle:** the leader's "fight" broadcast now lists who is fighting with them, and clicking any of those players' fleets opens the join dialog for the leader's battle (before, only the leader's fleet did).
- **Recovery after joint battles stopped offering enemy ships** when the enemy was a fleet copied from another player's world: the leader found no enemy losses (the logs had no "went down" line for either battle). The leader now also counts enemy wrecks still on the field, and logs what it found and what it skipped (unboardable, no recovery, errors), so the next test says exactly why.

## 30. Battle wreckage (0.1.10)

The enemy ships a joint battle's leader leaves are no longer sent to each joiner as a private offer (each joiner could recover every one of them). Once the leader's battle dialog closes, the leader's game puts one object at the battle's site, the battle's wreckage (`Wreckage`, our entity type `multisector_battle_wreckage` in `custom_entities.json`, drawn by the game's derelict-ship plugin as the biggest ship in it), holding those ships as `ShipJson` in its memory. Joiners are told it's there.

- It's shared like the other objects in space (`WorldObjects`, kind "wreckage"): every game gets it, and when its list of ships changes or it goes, everyone's copy follows.
- Opening it claims it first (`ObjectLocks`), so it's one player at a time, like salvage. Its own dialog readies the ships for recovery each time (the usual chances, d-mods and story-point recoveries, as before) and shows the game's recovery screen. What's recovered comes out of the list; once it's empty it fades away.
- Nobody comes for it: it drifts away after 30 days, as a derelict does. It's in the save like any object in space.
- **Joiners aren't prompted at all.** Their own lost ships wait in the same wreckage, on their game only (`JointSpoils`, kept in the save as before): its id and place are fixed when the fighting ends (`JointSpoils.wreckSpot`) and sent with each joiner's result, so the joiner's game puts the wreckage there at once (empty of enemy ships until the leader's arrive) and puts it back if it goes while their ships are in it (say another player emptied it of enemy ships). Its dialog shows both on one recovery screen; their own come back with their officers. Left 30 days, they're lost (AI cores back to the cargo). The result dialog no longer has "Recover ships", and nothing pops up on the map. Offers kept in a save from before this still pop up as before.

## 31. Wreckage fixes (0.1.12)

- **The leader's leftover enemy ships never reached the wreckage** in the 0.1.10 test: the leader's combat ended in a way our combat plugin didn't see (the battle ended from the menu, say), so the enemy's losses were never noted (no "enemy losses" line in the leader's log; `finishJoiners` ran from the campaign side). The leader now notes the enemy's losses every status tick while players are in the battle (`JointSpoils.watchEnemyLosses`), and an unseen end uses what was noted (`combatEndedUnseen`). They're cleared when a new combat starts, unless the last encounter's are still waiting for the leader's dialog to close (a pursuit is another round of the same encounter).
- **The wreckage is our own salvage pod** (`WreckagePod`, the entity's plugin): an armoured hexagon with an amber hazard band and a glowing teal core, slowly turning, with an amber glow pulsing around it, and its own amber map icon. Seen from 2000 away. Pods left by 0.1.10 keep the derelict look until they drift away.
- **Joiners couldn't see an enemy's hull, flux and CR when hovering over it.** The battle view makes its ships take no damage (the leader's game decides it), but the game counts a ship whose hull can't be damaged as untargetable, and hides those for untargetable enemies. Hull damage taken in the view is now 0.000001 of normal rather than 0: targetable again, and the leader's stream resets the hull every update, so it never shows.

## 32. Marks at any distance, systems marked, wreckage lasts 520 days (0.1.13)

- **Players' marks on the system and hyperspace maps vanished at a distance:** the markers only had a high sensor profile, which the game works out again; the detected range is what it reads (as for the players' fleets in `PuppetManager`). The markers now get that too, so they're seen anywhere, whatever your sensors.
- **The system each player is in is marked on the hyperspace map:** a second marker in their mark beside that system's star, named "Name (in System)", each player at their own angle around it.
- **Battle wreckage lasts 520 days** (was 30), and so do a joiner's own ships waiting in it.

## 33. Colonies belong to their founder, as their own faction (0.1.16)

Before, colonies belonged to nobody in particular. Every friend's world is a copy of the host's, where every colony is "the player's", so on a friend's game the host's colonies were the friend's own: they could manage them, and their game paid them the income. A colony a friend founded lived only in their copy and was gone with the next fresh copy.

`ColonySync`:
- **Owner:** each colony's market carries its founder's player name (`$multisector_owner`). A colony founded while connected is tagged by `PlayerColonizationListener`. At a game's first look in a session, colonies without an owner came with the host's save, so they're the host's; later untagged ones are the local player's.
- **Your colony, on your game,** is a normal player colony: faction `player`, player-owned, local resources and storage. Only your game runs it; only you manage it and get its income.
- **Your colony, on everyone else's game,** belongs to your faction there. Ten factions are kept for players (`multisector_captain_0` to `_9`, in the ten mark colours, based on the independents, in `data/world/factions`). The **host assigns** each player one (their mark's colour if it's free), keeps the list in its save (`multisector_captainSlots`, sector persistent data), and sends it to everyone with each player's look (`{"e":"captains"}`, on change and every 10 s). Each friend sends the host their look (`{"e":"captainlook"}`): the name and flag they gave their own faction (the player faction's overrides; their player name if they haven't named it) and their standing with every NPC faction. Every game dresses the factions accordingly (`setDisplayNameOverride`, logo and crest overrides), makes them cooperative with the player and with each other, and gives them their player's standing with NPC factions. Nexerelin's config for them (`exerelinFactionConfig`): no diplomacy or relation drift, no invasions, agents or colony expeditions of their own.
- **There, it's for visiting and trading:** not player-owned, so not in your colonies and no income; an open market for visitors; the owner's storage kept out of reach in the market's memory; a stand-in administrator named for the owner.
- **There, it doesn't run itself:** size, buildings and stability are the owner's. Stability is held at the owner's value with a flat modifier, so local conditions don't make it drift (and nothing like decivilization starts from a different stability).
- **The owner's game sends the colony** (`{"e":"colony"}`) whenever it changes (checked every 5 s) and once a minute anyway: name, size, stability, free port, industries (under construction, AI core, improvement, special item) and storage (cargo and ships). The host applies it (so it's in the host's save) and relays it; every game builds the colony the way the game founds one if it isn't there yet. Changes to a colony someone's docked at, and colonies of a player whose faction a friend doesn't know yet, wait and are tried again.
- **The host decides what NPC factions do to it:** if a player's colony changes to an NPC faction on the host's game (a Nexerelin invasion), the host sends `{"e":"colonytaken"}` and every game hands it over, the owner's included. A takeover anywhere else is undone at the next look (the colony goes back to its owner's faction, or to the owner on their own game).
- **Next session:** a fresh copy of the host's world has your colony as your faction's; your game sees you're its owner and makes it yours again (faction, storage back, the stand-in admin replaced by you).
- **Abandoning** sends `{"e":"colonygone"}`, and the other games remove it as the game does (`DecivTracker.removeColony`).
- **Markets:** a friend's own colony no longer takes the host's stock when they dock there (`MarketSync` skips player-owned markets). At another player's colony, visitors trade against the host's copy, as at any market.

Known limits (0.1.16): the faction's main colour is its slot's (the game can't change it at runtime), not the owner's; a player who changes their name loses their colonies' ownership; more than ten players share factions. The rest of 0.1.16's limits are lifted in 0.1.17 (section 34).

## 34. All of a colony kept in the host's save, and the host's NPC factions count (0.1.17)

The test group's point: a friend's world is a fresh copy of the host's save every session, so whatever the host's copy of a colony doesn't hold is lost to its owner next time. 0.1.16 dropped the administrator, hazard pay, growth and construction progress, and the friend's faction name and flag (the downloaded save's player faction wears the host's). And what NPC factions did to a colony on the host's game didn't reach its owner.

**Everything carried, and kept by the host.** The owner's report (`{"e":"colony"}`) now also has:
- **Construction:** under construction or upgrading, and progress in whole days.
- **The colony's condition:** disruption days per industry, and unrest (`RecentUnrest`).
- **Settings:** the build queue, hazard pay (incentives on and credits) and use-stockpiles.
- **Growth:** the population composition and weight.
- **The planet:** its planetary conditions (a terraforming mod changes them). Event and building conditions are left to each game.
- **The administrator:** the whole person (`ShipJson.person`), or "self" with the owner's name and portrait.

Storage now goes only when it changes, or with the once-a-minute resend, because ticking numbers would otherwise resend it constantly.

Every game keeps the report in the colony's memory (`$multisector_ownerState`) and holds the copy to it:
- **Size:** held at the owner's.
- **Disruption and unrest:** set to the owner's.
- **Construction:** progress put back every frame, so it never finishes on its own.
- **Administrator:** the owner's real one, in their faction.

When the owner's game takes the colony back from the host's copy next session, it puts all of that back: administrator (into the roster, placed at that colony), hazard pay, stockpiles, growth, queue and construction progress.

**The friend's faction and admins come back too.** The look a friend sends now says whether they named their faction (`named`), and lists the admins they've hired but not placed. Once per load, a friend's game applies its own look as the host kept it. It puts its own name and flag on the player faction, or clears the host's. It also replaces the roster, which in a downloaded save is the host's, with its own admins.

**The host's game is where NPC factions' moves count:**
- **Invasions, only the host's.** Every game except the host's marks player colonies (its own and other players' copies) `$nex_uninvadable`, the memory flag Nexerelin's `canBeInvaded` checks. The marks are taken off whenever the game is offline. So Nexerelin can invade a player's colony only on the host's game, and that takeover still goes everywhere (`colonytaken`).
- **Raids and bombardments on the host's game reach the owner.** The host compares its copy with the owner's last report every 2 s. More disruption (by over a day), more unrest, or a smaller size is an NPC faction's doing there. The host sends it (`{"e":"colonyhit"}`, with a sequence number), and the owner's game applies it: the same unrest, the same days added to each industry's disruption, and `reduceMarketSize` per size lost.
- **No double-counting.** The host counts the hit as pending on top of the owner's numbers until the owner's report lists that sequence number (`hits`).
- **Ruined on the host's game, ruined everywhere.** A copy that leaves the host's economy without being abandoned or taken sends `colonydeciv`, and the owner's game decivilizes it.
- **The owner's own game still counts.** Raids its NPC factions make on its own colonies, and the colony events only a player's own colonies get (crises, Pather cells), are part of the colony and reach the host like the rest of it.
- **While the owner is away,** a hit on the host's copy stays on it: the held numbers move to match it, so it's there when they download the save. Size, construction and stability stay frozen meanwhile; the colony doesn't run itself on the host's game.

Known limits: the faction's main colour is its slot's; NPC raids from the owner's own game also count, so a colony can be raided from both games; patrols around a colony are each game's own NPC fleets (fleet sync shares them where players are together); a player who changes their name loses their colonies; more than ten players share factions.

## 35. Nexerelin's world from the host (phase 1), and test-round fixes (0.1.18)

### Nexerelin: phase 1 (`NexSync`, `multisector.nex`)

The rule: Nexerelin runs the shared world on the host's game only. Every client follows it and keeps only what's personal.

- **Friends stand down** (`nexerelinFromHost`, default on). While connected, a friend's game switches off Nexerelin's planners through its runtime settings (`NexConfig`, read by its managers each time they plan): invasions and raids, NPC sat bombs, diplomacy, alliances and alliance offers, NPC agents, colony expeditions, the strategic AI, NPC colony growth and victory. The values are put back when the friend goes offline. Left on, as personal: vengeance fleets, your own colonies' crises, punitive expeditions against you, your followers' own moves.
- **Market owners are the host's.** The host sends every NPC market's owner and size (`{"e":"nexowners"}`), on change (checked every 10 s) and once a minute. The key is location and primary entity. Players' colonies (`ColonySync`'s) and hidden markets (bases) are left out.
  - **A market that changed hands:** a friend hands it over with Nexerelin's own `SectorManager.transferMarket` (or plainly without Nexerelin). Never while docked there.
  - **A market the friend lacks** on a planet (a colony expedition's): the friend asks (`nexask`), the host answers (`nexmarket`: name, faction, size, free port, industries), and the friend founds it the way the game does.
  - **A planet market missing from two host lists in a row:** decivilized on the friend's game.
- **Your own captures.** A market a friend took themselves (player faction locally, an NPC's on the host) is flagged `$multisector_captured`, and their colony report carries `captured`. Every game then transfers it to that player's faction and it's their colony (section 33).
- **News** (host → everyone, `{"e":"nexintel"}`, every 5 s on change, all of it once a minute): Nexerelin's invasions, counter- and respawn invasions, raids, Remnant raids, base strikes, sat bombs, rebellions, diplomacy, alliances, colony expeditions and respawn bases.
  - Each one carries its title, icon, faction, map location and, if it's aimed at a player's colony, the owner.
  - A friend shows it as intel of our own (`NexSync.Mirror`, tag "Host's world") and ends it when the host's does. It's skipped if the friend's own copy of that intel (from the save) is already there.
  - The owner of a targeted colony gets it marked important, and a warning.
- **Offline protection** (`protectOfflineColonies`, host, default on). While a player is offline, the host's game marks their colonies `$nex_uninvadable`. It also lifts their faction's relations to at least neutral with everyone, so no NPC faction targets them. It all comes back when they reconnect.
- **Building:** `dev.ps1` compiles against `ExerelinCore.jar` from the game's mods folder. Only `NexBridge` uses Nexerelin's classes, and it's loaded only when Nexerelin is enabled.

Not yet: whether the switches stop everything already under way. An operation that was in progress when the friend downloaded the save keeps going on their game, and its result is put right by the host's market owners.

### Fixes from the test round

- **Marks lost at a distance.** The game caps every sensor range at 5000 units (2000 in hyperspace). The detected-range bonus doesn't lift that cap; `setExtendedDetectedAtRange` does. Map marks and players' fleets now set it.
- **Systems marked on the sector map.** Each player's intel entry is placed on the star of the system they're in, not on their fleet, so the sector map always shows where everyone is.
- **Escort through jumps.** During our own jump, the next frames still saw us in the old system with them gone, and escorting stopped. Now it waits out the transition, and after landing gives their fleet 8 s to show up. If they left by Transverse Jump (no jump point leads there), we follow the same way when we have the ability, paying the same fuel (a light year's worth into hyperspace, free into a system).
- **Person bounties claimed for everyone** (`BountyClaims`). A bounty that came with the host's save is the same person and fleet on every game. When a game's bounty ends as the player's (paid or not), it sends `{"e":"world","w":"claimed"}`. The others remove their copy of the target fleet, so their bounty ends as taken by someone else, and say who claimed it. Bounties posted on one game only are that player's.
- **Battle Wreckage stays the same.** Each ship's recovery roll and d-mods were tied to a fresh id and the last battle, so they changed every visit. Now each ship has fixed dice: a seed from the wreckage and the ship's original id, stored from 0.1.18 on. The chance is still the game's (base, the ship's own, your fleet's recovery bonuses from salvage skills), so better salvaging still recovers more.

### No retirement (`NoRetirement`)

In a shared world, one captain retiring would end that player's game while the others played on, so the mod takes retirement out, for everyone, connected or not.

- **Forced (Extended mode, after 25-30 cycles):** `"ext_retirementMinCycles":0` in the mod's `settings.json`. `RetirementScript.isEnabled()` reads it every frame, so saves that already have a retirement date are covered too.
- **Optional (the Historian's "I've been thinking about retiring...", late game):** it starts the dialog through `RetirementScript.get()`. On the first frame after each load, the mod unsets the sector memory key that `get()` reads (`$retirementScript_ref`), so it returns null and nothing happens. The script stays in the sector (otherwise the core plugin would add a new one on the next load), and with both triggers gone it does nothing. The Historian still says the line and greys the option out: the bar event's own text, not changeable without replacing it.

## 36. Person bounties from the host, mission targets everywhere, contacts and blueprints kept (0.1.22)

### Person bounties from the host (`HostBounties`, `HostBountyIntel`, `sharePersonBounties`)

World postings are the host's; a player's own missions (bar, contacts) stay theirs (agreed plan in "Still to do").

- **The host posts them.** Every 10 s, if its open bounties changed, the host sends them all (`{"e":"world","w":"pbounties","full":true}`): ids of the person and fleet, posting faction, pirate or deserter, level, reward, days, hideout, and the target as the person (`ShipJson.person`) and the fleet's exact copy (`FleetLocks.exactCopy`), with where it is. Once a minute it sends them again without the fleets, for the days. A friend missing a fleet asks (`"pbask"`, at most every 15 s) and the next send is full.
- **A friend's game posts none of its own** while connected, once the host's list has arrived: the posting board's timer (`PersonBountyManager.getTracker()`) is held. Anything it posted anyway that the host's world doesn't have is ended (unqueued, so usually never shown) and its fleet removed. Only the game's own board's bounties: other mods' are left alone.
- **The host's bounties on a friend's game.** One that came with the save (same person or fleet id) gets the host's days. One it doesn't have is built: the host's captain (same person id) commanding the host's fleet (same fleet id, same ships, officers and damage) at the hideout, made important and neutral or pirate like the game's, and shown as `HostBountyIntel`. The game's own `PersonBountyIntel` can't be used: its person, fleet, faction and hideout are private with no setters. `HostBountyIntel` looks and pays like it (title, posting text, hideout rumour, partial ship list, reward and reputation), with a line saying it's the host's.
- **The same fleet everywhere.** Because the copy has the host's fleet id, the NPC fleet sync treats it like a fleet from the save: a friend following the host steers it as the host's; a friend who owns the system shows it, and a host following them steers its own. Claiming it keeps its captain (above).
- **Who wins:** `BountyClaims`, as for the save's bounties, now also for `HostBountyIntel`. The first win is paid on the winner's game and ends it everywhere else, with "Bounty claimed by ...". On the host, each claim counts toward the bounty level (`reportSuccess`), so bounties grow with the group. A bounty the host no longer lists (timed out, or ended there) ends on the friend's game too, unless its fleet is in a battle or dialog there; then it's tried again on the next list.
- **Not out of time mid-fight.** The game only keeps a bounty going past its days while its target is where the player is, and the host's timer, the one that counts, is usually somewhere else. Every friend says which targets it's engaged with every 5 s (`{"e":"world","w":"pbengaged","f":[fleet ids]}`). Engaged means: in a battle or dialog with the player, held by a player (`FleetLocks`), taken over for a fight, or shown in another player's battle. The host keeps those bounties, and any its own player is engaged with, at least a day from running out. The host's log says "the bounty on X would run out, but <player> is fighting its target", and the new days go out to everyone at once. A report lasts 30 s, so once the fight is over the bounty runs out on its own. A friend's copy doesn't time out while that friend is engaged with its target either. Not covered: system bounties and base bounties keep their own timers. **Not tested in a game yet.**
- **Saved** with the friend's world like any intel, so it carries on if they play on offline in that copy. The next fresh copy brings the host's own.
- Off (`sharePersonBounties: false`, or a host with it off): each game's own bounties as before.

Known limits: the copy is made from the host's fleet as it is, before the game fits it out on approach (no d-mods yet), so it can differ slightly from what the host would meet. Joint battles still pay the leader only (pitched item 7).

### Your mission targets on every game (`MissionTargets`)

A mission (bar, contact, mission board) is made and run on its player's game, and so is its target. Now everyone there sees it:

- **You own the system:** your target is published with your other fleets. Its tooltip on the other games says "X's mission target", and a lock on it is refused (`FleetLocks`, `"mission"` in the reply).
- **Someone else owns it:** your game sends your targets there itself, over the social channel (`{"k":"mt","loc":id,"l":[...]}`): positions 4 times a second, the fleet's exact copy (`FleetLocks.exactCopy`, with its faction) when it changes and every 5 s. Every other game there shows a stand-in, steered to your positions, ignoring and ignored by other fleets. It goes when you stop sending: you left, the target is gone, or you now own the system (an empty list says so at once; 3 s of silence does too). Stand-ins are taken away before every save.
- **Others can't fight it alone.** Clicking one says "This is X's mission target", with "Join their battle" while you're fighting it (`b` in the message, or the lock's reply). Only your game can complete the mission. Your targets never go after other players either (`PlayerAggro`).
- **Which fleets:** your game's fleets marked `$missionImportant`, but not bounty targets (reason `pbe`: those are the host's world and already everywhere). On a friend's game, also not the fleets that were already important when the copy loaded: those are the host's missions, which come with the copy.

### Contacts and blueprints kept by the host (`WorldBound`, `keepWorldProgress`)

Step 3 of the plan, for contacts and learned blueprints. Missions, story flags, standing and position come later.

- **The friend's game** checks its record every 5 s and sends it to the host when it changed: `{"k":"wb","v":1,"w":seed,"seq":n,"sum":fnv64,"d":text}`. The record holds contacts and blueprints, sorted, so equal text means nothing changed. A contact goes as the whole person (name, gender, portrait, faction, rank, post, voice, importance, tags, contact weight, standing with you), the market id and the `ContactIntel` state. Blueprints are the player faction's known ships, weapons, fighters and hullmods, plus the character's learned hullmods. Until the host answers with the same sequence and checksum, the friend's game sends it again every 10 s.
- **The host** checks it whole: format, its own world seed, the checksum, a sequence number, and the record's shape. It keeps it in the save's persistent data (`$multisector_worldbound`) under the sender's name, unless it already has a newer one, then answers `wback`. An older or conflicting sequence is refused (`"have"`); damaged stored records are never replaced. Every 30 s, when something changed, it writes a readable backup to `saves/common/multisector_worldbound_<seed>.json`. That file is never loaded.
- **A fresh copy** carries the host's records. Once connected (with the character chosen), the friend's game applies its own once, before sending anything:
  - **checked first:** the checksum, then the record parsed whole. If either is wrong, nothing changes, nothing is sent this session, and the player is told.
  - **contacts:** the copy's contacts are the host's, so they end there. The friend's come back: the same person if the world has them (by id), else made again with that id and placed at the market (people, important people, comm directory, mission hub). Each is in its state, with the friend's standing.
  - **blueprints:** added, never taken away. The copy keeps what the host's faction knows, because the game's default blueprints can't be told apart from learned ones.
  - **missing here:** a contact whose market is gone, or a blueprint this game doesn't have (a mod), is kept and sent again with every record, never dropped.
- **A copy you keep playing** (offline, or not downloaded again) is marked (`$multisector_worldboundLocal`: name, download id, sequence). Its older record from the download is never applied over what you did since. If the host turns out to have a newer record than this copy (`have`), the copy stops sending and tells the player to get a fresh copy (F8).
- **Off** (`keepWorldProgress: false`): as before. The copy's contacts and blueprints are the host's.
- **Storage** joined the same record in 0.1.25 (section 38).

### Fixes

- **A friend's copy of a bounty target stays the target.** Claiming a fleet rebuilt it as the owner's exact copy with every captain a new person. A person bounty checks that its own captain still commands the flagship, so a friend's bounty from the save was ended as "taken by someone else", or paid without a win. The exact copy now carries each captain's id (`captainId`), and `FleetLocks.fillExact` keeps a captain the fleet already has.
- **Your own mission targets stay on your map.** Arriving in a system another player already owns, your game hides its own NPC fleets, because that player's world is the one shown. A mission's target (bar, contact or story) is spawned by your game alone when you get there, so it was hidden at once and the mission had nothing to find. Fleets marked `$missionImportant` are now never hidden (and unhidden if they become important while you're there). Other players see it too (`MissionTargets`, above).
- **Fleets in a system you didn't reach first looked hidden.** In a system another player owns (host or not), the NPC fleets you see are your own copies steered to the owner's positions, or stand-ins, all with their AI off. The fleet AI is what switches transponders on (`TransponderAbilityAI`: patrols, traders, near friendly markets), and a transponder adds 1,000 to detected range and shows who the fleet is. Without it they were faint, short-range sensor contacts. `NpcInfo.extra` now also carries the owner's transponder (`t`) and detected-range modifier as `range = base * slope + intercept` (`da` slope to 5%, `db` intercept to 50 units), which covers going dark and burns too. Every frame the follower sets the transponder and puts one modifier (`multisector_owner_seen`) on its copy that brings its total to the owner's, on top of its own terrain and leftovers. Its own copies get their transponder back when the shared stretch ends.
- **Joining a battle after a timeout never worked again.** The leader kept a joiner in its list after the joiner's side had given up: on the 15 s "no answer" (while the leader was still deploying), or the 30 s "went quiet". Asking again only got "joined" back (or "you left", after leaving), never the battle's start (`cstart`) and ships, so the view never opened and nothing happened, every time, for the rest of that battle. Now:
  - asking again while already in the leader's list gets the whole battle again (`welcome`), and clears a leave, so you can come back in (ships that went in once still never go twice);
  - a joiner that gives up (no answer, gone quiet) tells the leader (`retreat`): out of the queue, and out of the list;
  - the leader's `fight` (every 2 s) counts as word from the battle while you wait to be let in, or while it lists you as in it, so a long deployment no longer times you out;
  - let in, but no `cstart` after 8 s: the join is sent again (up to 3 times; the leader sends the battle again; ships it already sent are ignored by the view);
  - gone quiet while the leader still fights: back to the join screen, to join again from there; what happened to your ships still comes back (`resultFrom`). Coming back into a battle you left takes its result as this join's.
- **Respawn: picking a player soft-locked, and the game's lone Kite came first.** The game asks for a respawn dialog only once, when the fleet is gone. If none is offered, it runs its own (a single Kite in Extended mode). `Respawn.wanted()` required being connected with someone else at that moment, so a friend who'd dropped during a long battle and was reconnecting got the game's respawn instead. Picking a player also kept the wrecked fleet object and sent it through `doHyperspaceTransition(fleet, fleet, …)` from inside the dialog. Now:
  - it's offered in any world we joined (`SessionGuard.joinedWorld()`), connected or not;
  - it only picks where you start again, with three choices, each the closest to where you went down: **the closest player's system** (at a friendly port there, or next to them if there's none; a player in hyperspace counts as being in the nearest system; turned off, with a tooltip, until another player's fleet is known, and refreshed every second so it turns on after a reconnect); **the closest system of a faction you choose** (a list of every faction not hostile to you that has a port, each with its nearest port and distance); **your closest colony** (off if you have none). Only if all three are impossible is there "Stay where you went down";
  - the respawn is done the way the game's own is: the wreck is removed, and a new fleet is placed straight into the chosen location (`setCurrentLocation`, `spawnFleet`, `setPlayerFleet`), with no jump. The new fleet is a Hound (flagship) and a Kite (`hound_Standard`, `kite_Standard`, or their `_Starting` variants), their skeleton crews (min crew, 12), 100 supplies and 100 fuel. Credits, officers and mission items carry over, along with the character's abilities and the transponder as it was. The 100 fuel is more than the two hulls hold (45), so it starts over capacity;
  - **the Recovery Corp** (`RecoveryCorp`, `RecoveryCorpBarEvent`, `RecoveryCorpSubmarket`): the rest of the cargo and the ships lost in that battle aren't gone. They go into the company's hold and can be bought back:
    - **Cargo** (since 0.1.25, section 38) is what the fleet had going into the battle: fuel, supplies, weapons, fighter chips, goods, crew and marines, everything but mission items (the respawn keeps those) and credits. By the time the respawn runs, the game has already taken most of it: losing every ship loses all the cargo aboard except crew, marines and special items (`FleetEncounterContext.handleCargoLooting`, `takingFromPlayer`), and the crew died with the ships. So `RecoveryCorp` keeps a copy of our cargo (`CargoAPI.createCopy`) once a second while we're out of battle (`getBattle() == null`, a valid fleet) and when a dialog opens. The hold gets, per item, the larger of that copy and what the wreck still has. Without a copy (wiped out in the first second after loading) it's the wreck's cargo as left, crew included. 0.1.22 to 0.1.24 took the wreck's cargo as left, without crew, so only marines and special items ever came back (6,500 credits' worth from a 9-ship fleet in the last test);
    - **Ships** are noted when a battle leaves us with no fleet (`reportBattleOccurred`, `Misc.getSnapshotMembersLost`, as the game's `CoreScript` does). The respawn copies each one with its loadout (weapons, fighter wings, hullmods and s-mods, as fitted: the game strips weapons only from ships it recovers, not from ones it loses) and name, made a D-hull, with one more d-mod of the destroyed kind (`DModManager.addDMods(v, true, 1, r)`), no captain, full hull and half CR;
    - **The hold** is one unlimited cargo, with the ships as its mothballed ships, kept in the sector's persistent data (`multisector_recovery_hold`). The service in hand is kept beside it: its market id (`multisector_recovery_market`) and start timestamp (`multisector_recovery_since`). Only game types go in, so the save never needs our classes. The hold builds up over several losses;
    - **The agent** is a bar event (`isAlwaysShow`) at every bar while the hold isn't empty. They list the hulls (up to 8 names), what the ships and the cargo would cost, and offer "Ask for their services". The event goes into `PortsideBarData` each session and is taken out before every save;
    - **The "Recovery Corp" tab** isn't for good. Hiring the agent puts the submarket (`multisector_recovery`, `data/campaign/submarkets.csv`) on that port's market at once, if it has a trade screen (open, black, military or local resources). It's taken off when you close the market and put back when you reopen it. The service ends (`RecoveryCorp.checkService`, every frame) when you leave that planet (another location, or more than 1,000 units beyond its radius), after 3 days (`SERVICE_DAYS`), or if the market is gone, whichever comes first. You're told, and it's back to a bar to hire them again. Hiring at another bar moves the service there. The first version's always-on flag (`multisector_recovery_hired`) is dropped on load. It shows the hold in the trade screen (cargo) and the fleet screen (ships), the same stock everywhere, at a 50% tariff: what it's worth plus the fee, so 150%. Ships are priced by the game from their hull value, which each d-mod lowers. It's buy only and never restocks, and `MarketSync` leaves it out of market sync;
  - systems tagged `do_not_respawn_player_in` are skipped, as the game's respawn does;
  - the log says which respawn ran and why ("fleet lost: our respawn / the game's respawn (session …, others …, joined …)").
- **Domain-era drones (and Remnant ships) in the battle wreckage.** They're unboardable unless you have Automated Ships (`auto_rec`, which the skill adds to `Misc.getAllowedRecoveryTags()`). The leader's game left them out of the wreckage when the leader lacked the skill, so a salvage-defender fight left nothing for a joiner who had it. Hulls tagged `auto_rec` (or their D-hull parent) now go in; each joiner's game checks its own skills when they open it (`Wreckage`), as before.

## 37. Fix: the host's Nexerelin news never ended on friends' games (0.1.24)

From 0.1.18, the host's `NexSync.sendNews` read an `IdentityHashMap` entry after removing it, which Java forbids ("Entry was removed"). So each time a Nexerelin intel left the host's list, the loop threw before sending `{"e":"nexintel","ended":true}`. Friends' mirrored copies of it stayed open until the session ended (76 times in one evening's test). The id is now read before the entry is removed. A check of every other entry-after-remove in the code found only plain `HashMap`s, where it's safe.

Also from the 0.1.23 check: the `v0.1.23` tag points at the 0.1.22 commit. 0.1.23's own changes (the Recovery Corp hired per port, for 3 days) were committed afterwards, as "MultiSector 0.1.23". The release zip matches that commit exactly.

## 38. A friend's storage kept by the host, and the Recovery Corp gets all the cargo (0.1.25)

**Storage.** A friend's world is a fresh copy of the host's save each session, so anything a friend left in storage at a port that isn't a colony (rented storage at a market, an abandoned station) was gone the next session. Their copy showed the host's storage there instead, which a friend could empty into a fleet that goes home with them in their character file. Colonies' storage was already kept (sections 33 and 34, `ColonySync`). Now it's on `WorldBound`'s record (section 36), with its checks, sequence, acks and backup:
- **What's kept:** every storage submarket (`Submarkets.SUBMARKET_STORAGE`) in the whole sector, not just the economy, because abandoned stations' markets aren't in it. Storage at a player's colony is left out (player-owned, the `player` faction, a players' slot faction, or `ColonySync.OWNER` set). For each, by market id: the cargo (`MarketSync.stacks`), the ships (`ShipJson.ship`), and `unlocked` if `StoragePlugin.isPlayerPaidToUnlock`. Empty, locked ones are left out. `check` validates the shape.
- **A fresh copy:** every such storage is emptied of the host's things and filled with the friend's own. The friend's ships are built first, so a failure leaves that storage as it was. A storage they paid to open is opened. Storage is never closed, since abandoned stations come open. The notice says how many were filled, and how many had the host's things taken out.
- **Missing here:** a port that's gone, or an item or hull this game doesn't have, is kept in `carried.storage` and sent again with every record.
- **Upgrading from 0.1.24:** a friend's record has no storage yet, so the first fresh copy has empty storage outside colonies (theirs was already lost), and fills from then on.
- **The gap is as for contacts:** a change in the last few seconds before the host saves may be missing from the next copy. (From 0.1.32 storage is kept with the fleet in the character file instead: section 41.)

**Recovery Corp cargo** (section 36): the hold now gets the cargo the fleet had going into the battle, crew included, instead of what the game left after taking it.

**The host's money matters, taken out of a friend's copy** (`HostLeftovers`). The test showed the host's colony income reaching friends. The colonies themselves were converted properly on friends' games ("visit and trade only": not player-owned, so they earn nothing there). The money was in the save:
- **The running income report.** Each day the game adds colony income, crew and officer wages and so on to `SharedData`'s current `MonthlyReport`, and pays its total at the end of the month (`CoreScript.reportEconomyMonthEnd`). A fresh copy carries the host's report, so a friend was paid the host's colonies' income for every day of the month before they joined, and charged the host's wages, in every session. Last month's report (with any debt the next month takes on) was the host's too.
- **Also the host's, and paid or charged to the friend on the copy:** a commission (monthly pay and bounties for kills), the Persean League membership (dues), the Sindrian Diktat fuel accord, the Galatian Academy stipend, the spacer start's debt, protection paid to a pirate base for the host's colonies (charged every day), commodity production contracts (paid monthly), custom production orders (built at month end, paid from the friend's credits), and Nexerelin agents (salaries; and they took the friend's orders and did their work again on the copy).

Once, right after the friend's character goes into a fresh copy (`ProfileApplier.markApplied`), `HostLeftovers.clear` does the following:
- **Income reports:** both start empty (last month keeps its date).
- **Commission:** ended as a resignation (`endMission`: the rep changes it made are undone). The friend's own commission (0.1.62, `character.Commission`) travels in their character file (`commission`: faction, and the standing changes it made) and is taken up again on the copy after the host's is ended, in the same world only (Nexerelin's own kind with Nexerelin). Ending the host's moves the friend's freshly restored standing, so that is put back from the character again first (`CharacterImporter.putBackRelations`). A character file from before 0.1.62 has no commission: take it again once.
- **League membership and Diktat accord:** ended.
- **Stipend, spacer debt and production contract payments:** their listeners are removed. **Pirate protection:** its listener and script (`HA_CMD.StationKingScript`) are removed.
- **Production queue:** cleared.
- **Nexerelin agents:** removed (`NexBridge.dropAgents`), with the player's operations under way. Those are ended rather than aborted, because an abort refunds part of the cost. NPC factions' operations stay.

The log lists what was taken out. And whenever `ColonySync` sees another player's colony (`theirs`), that colony's node is taken out of the running report (`HostLeftovers.dropIncome`). That covers the first moments before it's converted, on any game. The host's own game never runs `clear`.

For the next test, logged on every game:
- **On each fresh copy:** every economy listener left after the cleanup. Another mod's deal that pays or charges would show up there.
- **At each month's end** (`HostLeftovers.MonthEnd`): the income report's top lines and their parts. That's the report just paid, or about to be, whichever ran first.

## 39. Nexerelin phase 2: war fleets everywhere, NPC markets from the host, friends' hits go up

### War fleets near every player (`WarFleets`, `NexBridge`)

**The problem.** The game makes a route's fleets real only within 1.6 ly of its own player (`RouteManager.shouldSpawn`), and abstract everywhere else. Nexerelin's operations are routes whose spawner is the operation's intel (`OffensiveFleetIntel`): invasions (counter and respawn too), raids (base strikes and Remnant raids too), sat bombs, colony expeditions and defence fleets. Since phase 1 only the host's Nexerelin runs them. So for a friend far from the host there was nothing to see or stop, and their colony could fall to an invasion that was never there to fight.

**The host makes them real near friends.** Nexerelin replaces the game's route manager with its own (`NexRouteManager`, routes as `NexRouteData`), and that has a force-spawn switch.
- **Near a friend:** once a second, any war route within `NEAR_LY` (1.6 ly) of a friend's fleet (their puppet on the host's game) is set `forceSpawn`. Its fleet is spawned on the route manager's next pass, as it would be near the host, and its "days since seen" are kept at 0.
- **Letting go:** beyond `FAR_LY` (2.5 ly) of every friend, it's Nexerelin's again, and the fleet's own no-despawn setting is put back. Before every save, and when the session ends, every forced route is handed back.
- **Nothing to force:** in a game whose route manager isn't Nexerelin's yet (new, not reloaded), it logs that once and does nothing.

**The host shows them** (`{"k":"wf","l":[{h,loc,x,y,vx,vy,fa,st,b,[d]}]}`, social channel, 4 times a second). The list holds every war fleet in a place with a friend: anywhere in the same system, or within `NpcSync.PUB_RADIUS` of them in hyperspace. Each has its position, what it's doing, and its exact ships (`FleetLocks.exactCopy`) every 5 s or when they change. Handles start at 1,000,000 (`HANDLE_BASE`), apart from `NpcSync`'s. When the host follows a friend's world, its own war fleets there are never hidden, since they're everyone's world.

**A friend shows a stand-in** (mirror flag, its handle, AI off, ignoring and ignored by other fleets), steered like a mission target's. This is skipped when they follow the host's world in that place: there it's one of the host's fleets, shown the usual way. A stand-in nobody has sent for 3 s goes.

**Fighting one.** Clicking it asks the host (`NpcInteractionGuard`, `FleetLocks.request(host, handle)`). The host answers from `NpcSync`'s lock table plus its war fleets (`WarFleets.withWar`), wherever the host is.
- **While a friend holds it:** the host's fleet is frozen. The hold survives the host following someone else's world (`releaseHolds` skips war handles), and `ownerFrame` keeps it frozen.
- **The fight** is on the friend's PC, as with any shared fleet.
- **When their dialog ends**, they report the ships lost (`followerFrame`, now also run while they own their system). The host takes them off the real fleet.
- **The operation is told** (`NexBridge.noteLosses`; the route is found through `NexRouteManager.getFleetToRoute`, because only invasions tag their fleets with `$nex_routeData`): its route's damage becomes the share of its starting strength gone, the way `NexRouteManager.reportBattleOccurred` counts a battle. Nexerelin's own strength checks then follow, so a beaten invasion arrives weaker. A fleet with nothing left is despawned (`OTHER`), and its route goes with it.

**A friend's copy's own war operations**, under way when it was downloaded, are the host's. Every 2 s while connected, their routes are delayed a day (`setDelay`), so they don't move on. Any fleet of theirs that's out is taken in (`despawnRoute`), unless it's in a battle or a dialog. After disconnecting they carry on a day later. `RaidIntel.shouldCancelRouteAfterDelayCheck` is false, so the delay never cancels them.

**Not yet:**
- **A war fleet already in a battle on the host's game** (besieging a station, fighting a patrol) can't be claimed. The friend is told it's in a battle.
- **Stand-ins don't come after the friend.** The friend goes to them.
- **On the host's game, a war fleet doesn't meet a friend's puppet,** because NPCs ignore puppets.

### NPC markets as the host has them, and what a friend does to them (`NexMarkets`)

- **The host** sends each NPC market (the same ones as the owners, `NexSync.shared`) every 10 s when changed, and once a minute: `{"e":"nexstate","m":{key:{u,i:[ids],d:{id:days}}}}`. That's its recent unrest (`RecentUnrest`), its industries, and how many days each disrupted industry has left.
- **A friend** following the host's Nexerelin matches theirs: industries added or removed (never the population), disruption set, unrest set. This never happens at the market they're docked at.
- **What the friend did themselves goes up** (`{"e":"nexhit",key,by,u,s,d,deciv}`). A raid, a bombardment or one of their agents' operations shows as more unrest, longer disruption (beyond what the host's state allows for as it runs down, plus 1.5 days), a smaller market, or a ruined one.
  - **It only counts as the friend's** if they were at that market in the last minute (`visited`, from the dialog target), or their own Nexerelin agent just worked there (a `CovertActionIntel` of theirs ending or ended there).
  - **Anything else** is that copy's own roll of the dice, and the host's state replaces it.
  - **It's checked** every 2 s, and right before the host's state or owners are laid over the friend's world.
  - **The host takes it in:** it adds the unrest ("Unrest caused by X"), lengthens the disruption, shrinks the market or ruins it, then sends its state at once.
  - **Until the host's state for that market changes (or 20 s pass),** the friend leaves it as it is, and the owners' size isn't laid over it.
  - **A market the friend ruined** isn't asked for again as "founded on the host's game".
  - **A market that changes hands** on the friend's game because the host's owners say so gets its baseline reset (`rebase`). The capture's own unrest is the host's, already counted there.
- **Not yet:**
  - A rebellion a friend's agent starts.
  - A friend's raid's effect on the market's stocks (shared markets carry stock separately).
  - Bases (hidden markets) and players' colonies (`ColonySync`'s) are left out, as for owners.

## 40. Leaving and reloading while hosting, and the save picker (0.1.31)

Found in testing on 2026-11-29: the host closed their game and friends stayed in. Then the host loaded another save of the same world in-game and friends' games didn't notice.

- **The host's main menu ends the session at once** (`Session.worldClosed`, from `JointCombatHook`: the main menu's background battle runs combat plugins too, with `Global.getCurrentState() == TITLE`). Hosting stops with the usual goodbye, so friends get "The host ended the session". Before this, it took 90 s without a world frame. That check stays as a backstop for a main menu without its battle. A friend at the main menu leaves the host the same way.
- **The host's game closing ends it too.** Quitting, Alt+F4 or a crash sends no goodbye, but the connection closes cleanly (end of stream) or is reset by Windows. A friend's game now takes either as the host leaving (`hostEnded`), not a dropped network. A connection that times out is still waited out, with the friend's world paused and retrying.
- **Loading a save in the game while hosting:**
  - **The shared date restarts from that save** (`SharedClock.restart`, re-anchored at the next map frame). Before, the session's clock kept the previous load's date, so loading an older save pushed the world forward (the log said "caught up 44.8 days to the shared clock").
  - **Friends are asked at every reload.** Before, a friend who had chosen "Play on in this copy" was never asked again (`staleAgainst` holds the host load the copy was last found stale against). The host gets a notice, and the log records the dialog and the choice.
- **The launcher shares the save the game is playing.** A fresh save goes into the save the game has loaded, which may not be the one picked in the launcher. After the game saves for a downloading friend, the launcher looks for the save folder whose `descriptor.xml` just changed. If that's another save of the same world (same seed), friends get it from then on ("The game is playing ... now"). Before, they got the picked save, an older copy that was out of date the moment it loaded, so asking for a fresh copy could never fix it.
- **The save picker shows each save's own name** (the name typed when saving, the game's `<desc>` right after the mod list): "horror (horrorO)". Saves without one show the character name as before. A joining friend's lobby view still shows only the character name; adding the save name there needs a protocol change.

## 41. Storage kept with the fleet, and the world's date in the save list (0.1.32)

**The problem (2026-11-29 test).** A friend's fleet lives in their character file on their own PC, written at every save and when they leave. Their storage (section 38) lived in the host's save. So the two were saved at different times, in different places, and they drifted apart:
- **The host loads an older save.** Storage goes back to that save, the fleet doesn't. A ship put into storage since then is in neither place; one taken out is in both, and can be taken again.
- **The friend quits without saving.** Their storage record had already reached the host, but their fleet file wasn't written.
- **A friend joins on an out-of-date copy.** It carries an older record. The log had "Febs sent an older progress record (6, kept 12)" and a copy with Febs's Sindria storage empty.

**Now storage goes with the fleet.**
- **The character file** (`multisector_world_<seed>.json`) has `storage` (same shape as the record's: by market id, `cargo`, `ships`, `unlocked`). It's written at the same moment as the fleet (`WorldBound.storageForExport`), and it includes what's carried for ports or items that aren't here (`$multisector_storageCarried` on the copy).
- **Bringing the character into a fresh copy** of the same world puts it back (`WorldBound.applyStorage`): every storage outside colonies emptied of the host's things and filled with the friend's, as before. The copy is marked (`$multisector_storageOurs`): only then does an export write the copy's storage. Before that, an export keeps the file's last storage.
- **The record sent to the host** keeps only contacts and blueprints.
- **Upgrading:** a character file from before 0.1.32 has no storage. Then it comes from the host's record once, as before, and the character file is written at once ("storage now kept with the character").
- **Loading an older save no longer touches anyone's storage**, and quitting without saving loses fleet and storage changes together.

**The host's backup is used when an older save is loaded** (`WorldBound.mergeBackup`, once per load while hosting). `saves/common/multisector_worldbound_<seed>.json` is written every 30 s. A player whose record there has a higher sequence than the save's (checksum and shape checked) gets the backup's. This brings back storage lost to an older save before 0.1.32 (Febs's record 14 had five ships at Sindria). It also means a friend's contacts and blueprints no longer go back with the host's save. That matches the fleet, which never did.

**The save list shows the world's date** ("Mar 15, c206"), read from the descriptor's `gameDate` timestamp the way the game's own clock does (a default `GregorianCalendar`, the cycle as its year).

## 42. A friend's copy saves into its own folder (0.1.33)

**Found 2026-11-29:** a friend had a save called "horror4" that matched none of the host's saves. The game saves into the folder named in `campaign.xml` (`<saveDirName>`), not the one it loaded from. A downloaded copy still named the host's folder (`save_horror_8074...`). So a friend's game loaded `save_MultiSector_<host>` but saved into a new folder on their PC named after the host's save, with the host's save name. The friends' logs show it: `save_horror_8074...` (horror4), `save_horror_8125...` (horror5) and `save_horror_3387...` (horrorO), saved along with the host. Febs once loaded his own stray copy. Each one is the friend's copy of the world, under a name that looks like the host's.

- **After a download** the launcher sets `<saveDirName>` to the download's own folder (`GameInstall.pointSaveAt`). It streams the file, looks only at the start of each line, and changes nothing else, byte for byte. That takes about 0.15 s for a 15 MB save. The friend's saves go back into `save_MultiSector_<host>`.
- **The copy's save name** (`<desc>`) becomes its label ("Febs - leongd's world"), like its character name already was.
- **A download is reused only if it hasn't been played since:** the launcher keeps campaign.xml's size and time with the save's hash. A copy the friend has saved into is downloaded again.
- **Folders made before this** on friends' PCs (`save_horror_...` there) are left alone. They're the friend's old copies, not the host's saves, and can be deleted on the friend's PC.

## 43. A new character with Nexerelin: only the character steps (0.1.33)

**Found 2026-11-29:** making a new character to join showed Nexerelin's world-generation pages. Nexerelin's rules replace the game's whole new-game flow (`BeginNewGameCreation` at score 999): intro pages, "Configure the Sector?" (size, factions, random core worlds, and the rest), then the faction to join, the starting fleet, rank and assets, and a background. In a join the world is the host's, so the sector pages did nothing there. Their changes were also saved to the friend's own Nexerelin defaults (`Nex_NGCSetupData save`, `saves/common/nex_setupData`), changing their next single-player game.

- **`StartOptionsDialog` with Nexerelin** starts on a trigger no rule answers (`MultiSectorJoinCreation`). It then loads Nexerelin's values as its sector step would (`NGCGetExerelinDefaults`, through `NexBridge`) and fires `ExerelinNGCStep2`, the faction step. If that fails, it falls back to the full flow. A line says the world is the host's: the faction only picks the starting ships (no commission), officers come along, operatives don't.
- **Hidden:** back to the sector set-up (`exerelinNGCOptionsBack`), and the custom, free and dev starts. They depend on a new world's own scripts. If one of these is picked anyway (on another page of the list), the player is told it isn't offered, and the starts are shown again. The own-faction start was hidden in 0.1.34 (its soft lock was the paginated list below, not the start). From 0.1.35 it's offered again with a homeworld (section 44), along with the free start (own faction, no homeworld).
- **Fix (0.1.34): no faction pick did anything** (2026-11-29 test: it went nowhere and soft-locked, with nothing in the log). Nexerelin's faction list is a paginated list (`Nex_NGCListFactions` extends `PaginatedOptionsPlus` extends the game's `PaginatedOptions`). It makes itself the dialog's plugin, and on a pick it fires `NewGameOptionSelected` only if `isNewGameDialog()`, which is `Global.getCurrentState() == TITLE`. Our dialog runs in the campaign, so it fired `DialogOptionSelected`, which no new-game rule answers. Its failsafe then took the dialog back, so every option did nothing.
  - **The fix:** our rule `multisector_joinCreationOption` in `mod/data/campaign/rules.csv` answers `DialogOptionSelected` only in the join dialog. It uses our command `MultiSector_JoinCreationOption`, in the game's own `com.fs.starfarer.api.impl.campaign.rulecmd` package so the rules find it. The command hands the pick to `StartOptionsDialog.fromPaginated`, which fires `NewGameOptionSelected`. It stands aside while our own fallback to `DialogOptionSelected` runs (`passesPaginatedPicks`), so a mod's own dialog rule still gets its options.
  - **The log follows each step:** "new character: dialog open", then "picked <option>" (the panel buttons included), "no options left after ..." and "choices done after ...".
- **It finishes when the background would be picked** (`nex_NGCDoneWithBackground`). Backgrounds take effect as a new world starts, and Nexerelin's finalize step (scenario, d-mod script, setup-data save) never runs.
- **The rank's level comes along.** Lieutenant and Commander add XP to the start's character, and the game levels it up as XP is added (`CharacterStats.levelUpIfNeeded`, for any character). Nexerelin adds the story points itself. `ProfileApplier.applyCreation` used to reset to level 1; now it takes the level, XP, skill points and story points from the start's character. A vanilla start is level 1 with none, as before.
- **Officers come along:** Nexerelin's count (`ExerelinSetupData.numStartingOfficers`, set by each rank) or the vanilla start's one. They go on ships other than the flagship, then wait in the fleet. Operatives aren't made (a friend's Nexerelin agents are removed from a copy anyway).
- **The dialog's leftovers are removed** from the player fleet's memory: every key it added, Nexerelin's included (`$playerFaction`, `$corvusMode` and the like), as well as the `$ngc` flags.

## 44. Own-faction start for a joining player: a homeworld picked by the host (0.1.35)

In a real new game, Nexerelin's "Own faction" start gives the player a homeworld: `ExerelinProcGen.generate(true)` picks the best uncolonised planet near the core and makes it a player colony. That can't be run as it is in a shared world. It's seeded by the world's seed, so every friend would get the same planet, perhaps one already someone's. And nothing would put the colony in the host's save. `Homeworld` does it the multiplayer way:

- **The join dialog** offers "Own faction" again (and the free start, which has no homeworld). Finishing with `$playerFaction` = `player`, not the free start, sets `$multisector_wantHomeworld` on the copy (`ProfileApplier.StartFlags.homeworld`).
- **Once connected,** the friend's game asks the host (`{"e":"homeworldask","owner"}`, every 10 s until answered).
- **The host picks and reserves the planet** (`multisector_homeworlds` in its save, owner to planet, so asking again gets the same one and nobody else gets it). It answers `{"e":"homeworld","owner","loc","planet"}`, or `"none":true`.
  - **Allowed:** an uncolonised planet (condition-only market, no `$multisector_owner`, not reserved), hazard at most 175%. It must be in a system with no markets (no neighbours, as Nexerelin does by default), within 25,000 units of the middle of the core worlds' systems. Hidden, Remnant, unsafe and cut-off systems are left out.
  - **Score:** resources (farmland +25, rare ore +20, ore +15, organics and volatiles +10, habitable +20, ruins +5), minus hazard × 100, minus distance / 400.
- **Fix (0.1.36): no planet was ever found** in the test ("no planet free for FABLE's homeworld"). Every rule had to hold at once. Now the search is tried strictest first, then looser. (1) As above. (2) Neighbours allowed. (3) Within 45,000 units, hazard at most 250%, "unsafe" systems allowed. Hidden, Remnant and cut-off systems are never used. Each try logs its counts ("homeworld search (...): N systems, ... too far; M planets, ... too hazardous -> <planet>"), so it shows which rule ruled things out.
- **The friend's game founds it** as the game founds a player's colony:
  - **Population:** size 5 from 0.1.38 (size 3 before), as Nexerelin's own-faction homeworld (`NexMarketBuilder`: player HQ size 5, a patrol HQ, station list index 1, which is a battlestation, at most 2 productive industries). Population and Infrastructure, a spaceport, a battlestation (an orbital station in 0.1.37) and a patrol HQ (from 0.1.37), and, from 0.1.38, up to two productive industries for the planet's resources, richest first: farming (aquaculture on water), mining, then what the deposit feeds (refining for ore, fuel production for volatiles, light industry for organics). High ore and no farmland gives mining and refining.
  - **Markets:** local resources, storage (open) and the open market, with the player as administrator.
  - **Survey and system:** the planet fully surveyed and its system marked visited.
  - **Then** `ListenerUtil.reportPlayerColonizedPlanet` runs. `ColonySync` tags the colony as theirs and carries it to the host's save and to every game, as with any colony they found (sections 33 and 34).
- **Not done:** Nexerelin's care package (supplies in pods at the homeworld), its extra starting industries, and setting it as Nexerelin's player HQ.

## 45. A new character starts at their faction's home (0.1.35)

Before, a joining player's new character started wherever the host's fleet was in the save. A copy's player fleet is the host's, moved nowhere. Now, with Nexerelin, `StartLocation` places them as Nexerelin starts a new game (`StartSetupPostTimePass.handleStartLocation`):
- **Joining a faction** (or a random one): that faction's spawn point (`ExerelinCorvusLocations.getFactionSpawnPoint`, e.g. Avesta for the Association), if that faction still holds it in the host's world. Otherwise one of its markets, the bigger the likelier.
- **Own faction:** at first an independent market (any market that isn't hostile if there's none; from 0.1.36, before that any faction's, so a Tri-Tachyon port in the test). Once the host has picked the homeworld and the friend's game has founded it (section 44), the fleet moves there (`$multisector_startAtHomeworld`). If there's no free planet, it stays where it started.
- **Free start:** an independent market, else any market that isn't hostile, the bigger the likelier. A faction with no market left gets any market that isn't hostile.
- **Never** hidden markets, a player's colony (anyone's), or a system tagged `do_not_respawn_player_in`.
- **The fleet moves** once no dialog, menu or battle is open, and the player is told where they start. An imported character still goes back where they left off (section 22). Without Nexerelin, nothing changes.

## 46. A copy of the save the host loaded isn't out of date (0.1.37)

**Found 2026-11-30:** friends kept being sent to the main menu for a "fresh copy" when they had just downloaded one. The logs had "our copy is from load 1da0..., theirs is now 477c...", then "leaving for the main menu (for a fresh copy)".

**The cause.** Each load of the host's world gets a new random id (section 40's `epoch`), written into every save made during that load. A friend's copy was out of date whenever its id wasn't the host's current one. A friend who clicks Join and launch while the host's game is still starting gets the save from disk, the one the host is about to load (the launcher shares the last save while the game isn't hosting). That copy carries the previous load's id, and the host's load makes a new one. So a copy identical to the host's world was called out of date.

**The fix.**
- **Every host save also gets its own id** (`$multisector_saveId`). The host's load says which save it came from: `{"k":"epoch","id":<load>,"from":<save id>}`, on joining and on reloading.
- **A friend's copy is current** if it's from this load, or if it's a copy of exactly the save the host loaded and hasn't been played since.
- **Played since** means the friend saved it: `$multisector_copyPlayed`, set at a friend's save while connected and cleared in the host's saves. Such a copy has moved on from that save, so after a host rewind it's still out of date, as before.
- **Saves from before 0.1.37** have no save id, and are judged as before.

**Unchanged:** the host leaving (main menu, or the game closing) still ends the session for friends (section 40). The launcher then waits for the host and downloads their world, and the friend clicks Continue.

## 47. Tabbed out, and menus (0.1.38)

- **Tabbing out ended the host's session.** A game that isn't focused runs no frames, so the 90-second "no world frame" check stopped hosting. That check is off now. The main menu ends a session at once (`worldClosed`), and friends see the connection close when the host's game quits.
- **Opening a tab mid-flight froze your fleet after a moment.** The world waited while nobody was on the map (`holdWhileEveryoneBusy`), and a menu didn't count as on the map, though fleets keep flying in menus. Now a menu (`FleetState.MENU`, and the host's own `ClockSync.inMenu`) counts as on the map. Dialogs and battles still hold the world.

## 48. Friends' characters kept in the host's save, backups, host autosave

**Why.** A friend's character lived only on their PC. When the host loaded an older save, the world went back but the friends didn't, so they kept credits and ships from a future the world no longer had.

- **Which character is which: its own id.** Every character gets a `characterId` (a random id) when it's made: new (`applyCreation`) or brought in without one. It's kept in the copy's persistent data, written into every export (`CharacterExporter`), and carried along when that export is brought into a world (`applyImport`). Nothing about the player or their PC identifies a character, so a name change, a new PC or two players with the same name don't matter.
- **The vault** (`CharacterVault`). A friend's game exports its character every 2 minutes (on the map, the first time as soon as they've joined) and on every save, and sends it to the host when it changed: `{"k":"chr","id","d"}`.
  - **The host keeps the newest one** for each character id in the save's persistent data (`multisector_characters`, a map of plain strings), checked against its world seed, and notes who played it last (`lastPlayer`). So its next save has everyone.
  - **Two players can't be the same captain at once.** The host remembers which connected player is playing each character this session. Another player sending the same character is refused (`{"k":"chrno","by","name"}`): their game says who has it and disconnects, so they can pick another.
  - **A dropped connection** sends the character again on the next connection.
  - **Names are unique per session** (`Session`): the host refuses a player using the host's name, or another connected player's from a different address. The same name from the same address is a reconnect, as before. Contacts and blueprints (`WorldBound`) are still filed by player name.
- **Joining: the character selector** (`CharacterChooser`, the in-game "Choose your character" window, because only the game opens the save).
  - **"Characters in this world (N)"** lists every character in the host's save, newest first, plus this PC's own if the save doesn't have it yet. Each line has the name, level, who last played it and when, and the picked one's details sit on the right. "Use my exported character" and "New character" are as before.
  - **Pre-picked:** this PC's own character (by id), else the one this player name played last (a new PC), else nothing.
  - **The host's save's copy wins,** so a rewind rewinds the player too. If this PC has a newer copy of the same character (more than 5 s later), a box uses that instead.
  - **"Bring my character back without asking"** brings in the pre-picked one, and opens the selector when there's nothing clearly theirs.
  - **Picking is on trust:** anyone can pick any character. Only playing one at the same time as someone else is stopped.
- **Backups** (launcher, `CharacterBackups`). Before each join, every world character file that changed is copied to `saves/common/multisector_backups` (the last 5 per world). **Restore character...** puts one back, backing up the current one first, and flags it (`multisector_use_pc_character`) so the next join uses this PC's copy once over the host's.
- **Older downloads deleted.** After a download, the launcher deletes other download folders (`save_MultiSector_*`) of the same world. That's earlier downloads, or downloads from a host who used another name, so the Load list has one copy. Characters aren't in those folders.
- **Host autosave** (`hostAutosaveMinutes`, default 10, 0 = off). It saves every N minutes while friends are on, on the map only; a dialog or menu pushes it back 15 s. A save for a joining friend resets the timer. This keeps fresh copies, and the characters in them, recent.
- **Not yet tested:**
  - The host loading an older save brings friends back to their characters as of then.
  - A new PC finds its character in the selector (pre-picked by player name). A second player picking a character someone is on as gets "X is already playing ..." and is disconnected.
  - Restore character... is used once and then the host's copy wins again.

## 49. Fix: one player, one name; friends' positions current in every host save

From the test logs (30 Nov):
- **"Their colony turned independent."** Febs saved their own copy by accident, then loaded it from the game's Load menu. A player joins under the name they connect with, and colonies are tagged with it (`ColonySync.OWNER`), as are contacts and blueprints (`WorldBound`).
  - **Two join paths used two names.** The character chooser and the start options join with the character's name ("Febs"). Loading an already-played copy (`AutoConnect`) and the F8 window joined with the launcher's name ("Leong Mun Hong").
  - **So Febs's game took Loutron for another player's colony** ("colony Loutron is Febs's: visit and trade only"), and showed it under its faction slot. Until a slot gets its player's name and flag, it has the independent traders' logo, so it looked independent. The host's world never changed it.
  - **Now `ProfileApplier.sessionName`:** once a character is chosen in a copy, every way of joining from it (`AutoConnect`, the F8 window, and reconnects, which reuse the last join) uses that character's name. Before a character is chosen, it's the launcher's name. Hosting is unchanged.
- **"Spawned next to the host instead of at home."** The host had saved copies of the game by hand (three slots in one session) and loaded `save_kongobongo_6121…`, an earlier one. A friend's fresh copy then brings in their character as that save has them, position included: the world and its players go back together (section 48). That's as designed.
  - **The real gap:** a friend's character reaches the host every 2 minutes at most, so a save could keep them where they were up to 2 minutes earlier.
  - **Now `CharacterVault.beforeSave`:** in `beforeGameSave`, before the players' fleets are taken off the map, the host writes each connected friend's position, read from their fleet on its map, into their character in the save.
- **Tip for hosts:** saving a copy, or loading an earlier save, rewinds everyone with the world. Load the newest save to carry on.
- **No player names in downloaded copies.** The launcher used to name a download's folder after the host's launcher name (`save_MultiSector_leongd`), and relabel it in the game's Load list as "<your name> - <host>'s world". Now the folder is named after the save's own captain (`save_MultiSector_<captain>`; the prefix stays, since it's how downloads are told apart from your own saves and the only folders ever deleted). The save keeps its own name and captain in the Load list, as the host saved it. Older `save_MultiSector_<host>` folders of the same world are removed after the next download.

## 50. Friends' saves, and loading an old copy

**Saving works** (checked in the 30 Nov logs).
- **When a friend saves** (`SessionGuard.beforeSave`, connected), their game exports the character, sends it to the host's save (`CharacterVault`) and asks the host to save the world (`SAVE_REQUEST`). The host saves on the map ("Febs saved, so we saved the world: true"), and that save tells every friend to save along with it.
- **The host's save then has each friend where they are** (section 49). A friend's game doesn't autosave while connected.

**Loading was the hole.**
- **An old copy loads quietly.** A friend who saves their copy and later loads it again from the game's Load menu gets the world as it was when they saved. The host plays on, so their date, fleets, colonies and own character are behind (31 days behind in the test).
- **It wasn't caught.** The out-of-date check only compared the host's load ids, and those don't change when the host just keeps playing.
- **Mods can't block the game's Load menu,** so the copy is caught as it connects instead:
  - `SessionGuard.forget` (on every load) notes whether the copy is one the friend saved themselves (`$multisector_copyPlayed`). The host clears that key in its own saves, so a fresh download is never marked.
  - Such a copy counts as out of date when the host's world id arrives, whatever the host did.
  - **Only a fresh copy** (`allowOldCopy`, default false). The out-of-date prompt offers only "Get a fresh copy", and Escape does the same. The fresh copy brings the character in from the host's save. `allowOldCopy: true` brings back "Play on in this copy".
  - **Leaving such a copy doesn't export its character.** It's the old one, and mustn't write over the newer one on the PC.
- **Playing an old copy offline is still possible.** It's caught on connecting: only a fresh copy, with the character from the host's save, so offline progress doesn't carry over.
- **Quickload (F9) is blocked in a friend's copy** (`SessionGuard.blockQuickload`, unless `allowOldCopy`). Any copy with a character chosen in it qualifies, connected or not; the host's own world doesn't. The campaign input listener consumes the key's events before the game sees them, and the player is told why.
  - **Not yet tested:** that the game's quickload ignores consumed events.
  - **Only the default key is caught.** A rebound key, the in-game menu's Load and the main menu's Load can't be blocked by a mod; those are caught on connecting, as above.
  - **Quicksave (F5) stays:** a friend's save makes the host save the world.

## 51. No save list in the launcher: friends wait for the save the host loads

Since 0.1.39 the game hosts whatever save it loads. The launcher's save list then only set which save was shared before the game had one loaded. A friend who downloaded early got that save, possibly not the one the host went on to load.
- **Hosting tab:** no save list. **Host and launch** starts the lobby and the game; the host loads the save to play in the game (Continue or Load). The session file for the game has no save in it (`characterName`, `seed` empty); in host mode the game hosts what it loads anyway.
- **Lobby** (`LobbyServer`): starts with no save, and doesn't zip one at start.
  - **While the host's game isn't hosting** (`GameLink.isHosting`), every check and download gets a reply with no save details, nothing to download, and "not hosting".
  - **Once it is,** a download (or the first check, while no save is known yet) asks the game to save. The lobby shares the save folder the game wrote (`followSavedFolder`, looking through the saves folder). If the game can't save, there's still nothing to give, and the friend tries again.
  - **Never the last save on disk instead.**
- **Friends' launchers:** "Download save" is enabled only while the host's game is hosting, and `LobbyClient.download` refuses otherwise. "Join and launch" waits (checking every 10 s, as before), then downloads the save the host loaded and starts the game. The host's info says "their game hasn't loaded a save yet".
- **Note:** the first check after the host's game starts hosting makes it save once (that's how the save is found), with the same notice and short hold as a friend's download.

## 52. The launcher's progress on the main menu; only the host saves

**On the main menu** (`MenuStatus`). A friend waiting at Starsector's main menu, for the host to load a save or for a fresh copy, saw nothing of what the launcher was doing.
- **The launcher reports** to a common file (`multisector_launcher_status`: kind, text, time):
  - **wait:** while it waits for the host, refreshed every 10 s;
  - **busy:** the host's game saving a fresh copy, then the download's percentage every second;
  - **ready:** "Click Continue", with the save's name;
  - **error:** anything only the launcher can sort out (a failed download, mods that don't match, another MultiSector build, the host unreachable, an hour of waiting).
- **The main menu shows it.** The main menu's background battle runs the mod's combat plugins (`settings.json` `plugins`), so `MenuStatus` reads the file twice a second there. It draws one coloured line near the top left (a game label, `orbitron20aabold`). A line goes after 2 minutes (30 for "ready"), and loading a world clears it (`AutoConnect`).
- **On an error the launcher also comes forward** (`needYou`): restored, brought to the front and flashed in the taskbar, as far as Windows allows. Forcing the game out of fullscreen isn't reliable, so it doesn't try.

**Only the host saves.**
- **On a friend's copy, F5 (quicksave) is consumed.** It asks the host to save instead (`SessionGuard.askHostToSave`): the character is exported and sent to the host's save first, then `SAVE_REQUEST`. The host saves the world, and that save tells everyone's game to save along with it.
- **F8 has "Save (the host saves)"**, which does the same.
- **Not connected:** nothing is saved, and the player is told; the character is still exported to the PC.
- **The in-game menu's Save can't be removed by a mod.** It still writes the copy and asks the host to save, and a copy saved that way is out of date if loaded again (section 50).
- **Not yet tested:**
  - that the game's quicksave and quickload ignore consumed keys;
  - where the label lands on the main menu at different resolutions.

## 53. Fix: Continue loads the downloaded world

Continue never loaded the download; everyone used Load. The game doesn't pick the newest save: it keeps the last save it used in Java's preferences (`HKCU\Software\JavaSoft\Prefs\com\fs\starfarer`, key `continue`, e.g. `..\\saves/save_raygus_8030746744712814235`), and Continue loads that.
- **Rewriting the save date and file times did nothing** (`touchSaveDate`, still done for the Load list's order).
- **Now `GameInstall.setContinue`:** after every download (or "already up to date"), the launcher writes the downloaded copy's folder into that preference. It keeps the prefix as the game wrote it, and flushes. If it can't, it says to use Load.
- **If the game is already on its main menu,** Continue may still show the old save until the menu is rebuilt. The main menu's status line says "Click Continue (or Load "<save>")".
- **Our own button: "Join the host's world"** (`MenuStatus`, top right; LunaLib's Mod Settings and Version Checker buttons are top left, and the old status line overlapped them).
  - **Drawn and clicked by hand,** as LunaLib does: a GL rectangle, mouse polling, a game label for the text.
  - **Live only when the launcher reports the world ready.** It then picks the main menu's own CONTINUE item (`AppDriver` → `TitleScreenState.menuItemSelected`, the item found by its enum name "CONTINUE").
  - **Why that loads the download:** Continue's loader (`CampaignGameManager`, the continue flag) reads the `continue` preference when used, not when the menu was built, and the launcher has just pointed that at the download.
  - **The launcher's status line** (waiting, downloading %, ready, errors in red) sits under the button.
  - **Only during a MultiSector join** (no status file otherwise), so a host never sees it.
  - **Not yet tested in the game:** where the labels land, and starting the load from the main menu's plugin.
- **The same preferences hold the key bindings:** quicksave `QUICK_SAVE_1` 63 (F5) and quickload `QUICK_LOAD_1` 67 (F9), which matches the keys `SessionGuard` catches.

## 54. From the 1 Dec test: friends' copies are never saved; old copies caught after any load; "Get a fresh copy" on the main menu

**"Friends can still save with F5."** F5 did what it should: "asked the host to save the world" is in the friends' logs, and their copy wasn't saved by it. But the host's save then tells every friend's game to save along with it ("saved along with the host: true"), so their games still saved, and the copies that made were ones to load by mistake.
- **Now `saveWithHost` is false by default.** When the host saves, a friend's game only exports its character (to the PC, and to the host's save through `CharacterVault`), and its copy of the world isn't written. `saveWithHost: true` is the old way.
- **The vault now checks every 30 s** instead of 2 minutes (it sends only when the character changed), so the host's saves have characters that fresh.
- **The host's own F5 is the host saving the world,** as it should be.

**"Loading from the menu doesn't force a fresh copy."** The check for a copy the friend had saved themselves ran when the host's world id arrived, and that only comes when a friend connects. Loading from the game's Load menu while connected keeps the connection (same world), so nothing checked it.
- **Now `SessionGuard.forget`, on every load,** marks such a copy out of date right away if the friend is connected. The prompt then offers only "Get a fresh copy".

**"Get a fresh copy" on the main menu** (`MenuStatus`), under "Join the host's world":
- **It writes the same request the game's F8 "Get a fresh copy" does** (`multisector_rejoin.json`: the launcher's last host, from its session file). The launcher checks for that every second and downloads.
- **Its progress shows under the buttons,** and "Join the host's world" lights up when it's ready.
- **When it shows:** while the launcher's last session is a join from the last 24 hours. It's off while a download is under way, and for 15 s after a click.

## 55. From the second 1 Dec test: loading while connected, the host's captain exported as a friend's, the main menu crash

**Loading a save while connected.** Since friends' copies aren't saved (0.1.48), every MultiSector copy a friend can load is a clean download. That holds the host's captain until the character chooser swaps theirs in.
- **What happened:** Febs loaded one from the game's Load menu while still connected. The connection carried on (same world), so `AutoConnect` didn't run its join (already connected) and the chooser never opened: they played as the host's captain.
- **Worse, the mod exported that character as theirs** ("exported our character (for the host's save): chuky"), to the PC and to the host's save. The next fresh copy then brought "chuky" back as theirs ("imported character chuky").
- **Fixes:**
  - **Leave first.** `SessionGuard.worldLoaded` (the first thing on every load): a friend who loads any save while connected leaves the session. `AutoConnect` then treats the load like any other: a clean download gets the chooser, and a copy they saved gets the old-copy check on connecting.
  - **Export only our own character.** `SessionGuard.exportCharacter` (every export, and so every send to the host's save) does nothing in a friend's copy without their character in it: no character applied (`ProfileApplier.appliedFor`), or the chooser still pending.
  - **Never auto-bring the host's captain.** `CharacterChooser.bringBack` won't bring in a character named like the copy's current player, who before the chooser is the host's captain. It opens the chooser instead.
  - **Recovery for Febs:** the launcher's Restore character... has their character from before each join.

**The main menu crash.** "Join the host's world" (0.1.48) was drawn by hand and loaded the world from inside the main menu battle's update. The rest of that frame then ran another mod's combat plugin (GraphicsLib's `ThreatInjector`) against the half-loaded world: a NullPointerException, and the game closed.
- **Now `MenuStatus` is a real game panel** (`createCustom`, added to the screen panel, top right) with game buttons. They're clicked through the UI's own input, as the main menu's own buttons are, so the load starts where Continue's does.
- **Same contents as before:** "Join the host's world", "Get a fresh copy", and the launcher's line under them.

## 56. The Esc menu's Save and Load are off in a friend's copy; the main menu's Continue and New Game during a join

The game's Esc menu (a panel in `com.fs.starfarer.campaign.save`, no API) has Save, Save As, Load Game and Save & Exit.
- **`MenuLock`**, from `SessionGuard`'s script (it runs while paused), finds the menu on the campaign screen panel while `isShowingMenu()`. It disables those four buttons every frame, found by label in the menu's UI tree (`UiWalk`: the game's panels and their public `getChildrenCopy()`). Load Game stays on with `allowOldCopy`.
- **No java.lang.reflect.** The game refuses to load a mod class that uses `java.lang.reflect.Field` ("File access and reflection are not allowed to scripts"; the startup probe shows it). The first version of both locks read the menus' button fields that way, so the class wouldn't have loaded and the main-menu panel would have gone with it. Walking the UI tree needs none.
- **A friend's copy** (`SessionGuard.friendsCopy`): not hosting, and connected or connecting, joined this load, a character applied, or the chooser pending. The same test now gates F5/F9, so a fresh download before the chooser is covered too.
- **When the menu opens:** the character is exported (Exit doesn't save) and a notice says F5 asks the host to save.
- **If the buttons aren't found** (another game version), one warning is logged and the menu is left as it is; the after-load checks (section 55) still catch a load.

**The main menu's Continue and New Game are off while the MultiSector panel is up** (a join from the launcher in the last day, or a launcher message).
- **Why:** Continue loads whatever was played last, and New Game starts a world nobody else is in. "Join the host's world" is the way in; it calls the menu's Continue action directly, so the disabled button doesn't stop it.
- **How:** `MenuStatus` finds them by label under the main menu widget (`com.fs.starfarer.title.C`) in the screen's UI tree every half second. It turns them off again every frame, because the menu turns Continue back on by itself. Load Game stays on; a load is checked after it.
- **"Play on my own"** (a third panel button) puts the panel away and turns both buttons back on, until the launcher starts a new join or writes a new message.

## 57. Mods' ship systems shown in the battle view

**Test:** a joiner flying an Apex Komodo saw its Entropy Consolidator (`apex_thorns`) "not work".
- **On the leader's game it did work.** F is sent as `USE_SYSTEM` to `RemotePilot`. The system is a `STAT_MOD` (damage taken cut while active, a `DamageTakenModifier`, "thorn" shots on `unapply`) and doesn't depend on being the player's ship.
- **The view never switched it on.** Mods' scripts were never run in the view (section 20's audit), so the joiner saw nothing.

**Now:**
- **Mods' systems of the self-contained kinds run in the view.** These are the `FORCIBLE_SYSTEMS` types (stat, engine, shield, reload, phase cloak). Teleports, drones and weapon systems are still never switched on, whoever made them. Setting: `viewModSystems` (default true).
- **The risk is a crash mid-battle,** inside the engine's update where nothing can catch it. `ViewSystems` keeps a common file (`multisector_view_systems`). A mod system is written there as "trying" before it's first switched on, and moves to "ok" after 3 s of the view running. At the next game start, anything still "trying" means the game went down with it: it goes on the "bad" list and is shown without switching on from then on (logged). Deleting the file retries everything.
- **A target first.** Some mods' "stat" systems assume what the AI always has when it uses them: a target ship. Apex's bifurcator (`ApexBifurcator.kt:129`, `target!!`) crashed a joiner's game the first time the view switched it on, because the view ignored the target the leader sends with every system use (`csys`) for systems it switches on from the stream. Now that target is always applied. Before a mod's system is switched on, a ship still with no live enemy target (the `csys` not here yet) is given the nearest enemy ship, and its mouse target and the AI's `SYSTEM_TARGET_COORDS` are pointed there. With no enemy left, the system isn't switched on.
- **Still not possible:** a mod system that only works for the player's own ship (reads `getPlayerShip`, or player input directly) still does nothing on the leader's game, where a joiner's ship is an allied one.

## 58. Saving gaps closed; the battle view's objectives and effects

**A friend's copy is never saved by the mod or the game:**
- **Autosave** stays off in any friend's copy (`SessionGuard.friendsCopy`), not only while connected. A friend who dropped out and played on used to get an autosave: an old copy to load later.
- **The host ending the session** no longer saves the copy before going to the main menu (only with `saveWithHost`). The character is exported as before.
- **Any save made in a friend's copy is marked as theirs** (`PLAYED_KEY`), connected or not. Before, only saves made while connected were, so an offline save looked like a clean download when loaded, and could pass as the host's current world.
- **Quickload and quicksave follow the player's own keys** (`QUICK_LOAD`, `QUICK_SAVE` through `getControlStringForEnumName`), not only F9 and F5.

**Objectives in the joiner's view:**
- `cstart` carries the leader's objectives (type, place, importance, owner). `MirrorCreation` places the same ones (`addObjective`), so the joiner sees them, and capture, control and assault orders from their command map reach the leader (who already matched an objective within 400 units).
- Twice a second `cobj` sends who holds each one and the capture in progress. The capture bar lives in `BattleObjective`'s private `capOwner`, `capProgress` and `capDir`; `Capture` reads and writes them through method handles (`privateLookupIn`, which the sandbox allows). The view puts them back every frame, since its own ships near an objective would take it otherwise. If the handles can't be had, only the owner is copied (API).

**Effects in the joiner's view** (the "not working" feel):
- **Systems that can't simply be switched on** (teleports, drones, mine and drone strikes, mods' targeted ones): each time one starts on the leader's game, `csys` sends where it was aimed (the AI's `SYSTEM_TARGET_COORDS`, the flown ship's mouse, its target, or ahead) and its target ship. The view aims its ship the same way (mouse target, AI flag, ship target), clears its cooldown and charges, and gives it `USE_SYSTEM`: the game's own path, which sets every spot a teleport needs (the 0.0.3x crash came from `forceState`, which skips it). The flown ship's command block lets that one use through. Each is guarded like section 57 (`use:<id>` in `ViewSystems`). Setting: `viewSystemEffects` (default true).
- **Armour damage marks:** once a second, each damaged ship's armour grid (16 levels a cell, two cells a byte, base64) goes out as `carmor` when it changed, and everything again every 15 s and to a newcomer. The view sets its ships' cells (`setArmorValue`); they can't be damaged themselves.
- **Muzzle flashes and fire sounds:** each shot the view shows from the stream gets the weapon's muzzle flash (`spawnMuzzleFlashOrSmoke`) and its fire sound, once per weapon per update.

**Not tested in a game yet.** To check: a teleporting ship (Wolf, Afflictor) and a drone ship in a joint battle, objectives changing hands and the capture bar, damage marks building up, flashes and sounds; the joiner's log for "switching on mod ship system" and "couldn't use".

## 59. Friends' homeworlds stay out of claimed systems

**Problem:** a friend taking Nexerelin's "Own faction" start was given Ithaca. Penelope's Star is claimed by the Luddic Church (`$claimingFaction`, set when the sector is made with `factionsClaimUnpopulatedCoreSystems`; Duzahk and Tia-Taxet are the Hegemony's the same way), and colonising it brings Luddic retribution. Nexerelin's own pick ignores claims, and ours favoured empty systems, which is exactly what those claimed systems are.

**Host settings** (`multisector.json`), on top of what section 36's search already does like Nexerelin:
- **`friendHomeworldAvoidClaimed`** (default true): every pass first skips systems the game counts as claimed (`Misc.getClaimingFaction`: the system's own `$claimingFaction`, or the strongest territorial faction with a colony there; players' colonies don't claim). Only if no unclaimed system has a planet anywhere are claimed ones tried, with a warning in the log.
- **`friendHomeworldNeighbours`**: `emptyOnly` (systems with no colonies, near then within 45,000), `emptyFirst` (default, as before: empty, then with colonies, then far), or `allow` (any system, best planet wins, as Nexerelin's own default).
- **`friendHomeworldExclude`** (default `["ithaca"]`): planets never given, by id or name, for story planets in unclaimed systems or mods' ones.
- The search log line now counts claimed systems skipped.
- **Set from the launcher's "Host settings" tab:** a choice of the three system modes and a planet list (avoiding claimed systems is always on there; only `multisector.json` turns it off, and the tab's file can't), saved as you change them to a common file (`multisector_host_settings`). The host's game reads it again each time it picks a homeworld (`MultiSectorConfig.refreshHostSettings`), so changes apply without a restart and survive mod updates. It overrides `multisector.json`, whose values stay the defaults when the tab was never used.

**Not tested in a game yet.** To check: a friend takes the own-faction start; the host's log has "homeworld search (...): ... N claimed" and a planet outside Penelope's Star, Duzahk and Tia-Taxet.

## 60. Every menu keeps the fleet moving; leaving a planet no longer flies off

**Menus** (`ClockSync.inMenu`, used by the clock and by `Escort`'s menu movement): besides the core screens, the Esc menu and this mod's own windows (F8, players, chat: dialogs on our own fleet) now count. The date follows the world in small steps there, and the fleet flies its course, as in the core screens since section 20. A dialog with a planet, station or other fleet still doesn't: docked or in an encounter, the fleet stays put (vanilla too).

**Leaving a planet:** `Docking.reattach` put the fleet back beside the planet after the date caught up, but its course was still the spot it flew to when it docked, where the planet was then, so it flew off there as the dialog closed. Now it's also stopped there (course set to where it is, no velocity). It was also pulled back to the planet at every catch-up step for 5 s, even after a new course; now a course of the player's own lets it go.

**Docked, the planets don't freeze any more** (`ClockSync.docked`: a dialog with a planet or station, and the trade or refit screens opened from it). Like a menu, the date follows the world in small steps and the planets here keep orbiting (`ClockAccess.follow`), and `Docking.reattach` keeps the fleet at the same spot beside the one it's docked at, every step. Before, everything here froze until the dialog closed, then jumped. A dialog with another fleet still waits and catches up after. If nobody is on the map, the world itself holds (`holdWhileEveryoneBusy`), so nothing moves then either, as before.

**Not tested in a game yet.** To check: Esc menu and F8 open while moving (the others see the fleet go on); dock at a planet a while (the planet and your fleet move together, the date runs) with someone on the map, leave, and the fleet stays beside the planet; click away at once and it goes.

## 61. Stations in the battle view; a destroyed base ends everywhere

**From the 2 Dec test:** a joiner's view of a station battle never showed the station: "battle view can't make Conriat Donjon (missing here: [ship Conriat Donjon])", every second. Ships with modules were only rebuilt from their stock variant id, and this station's wasn't one the joiner's game had under that name. Even when one was found, its modules (most of a station's guns and armour) weren't streamed: no module damage, fire or kills.
- **`ShipJson`** now writes a ship's modules with their own exact loadouts (`modules`: slot -> variant), and rebuilds a multi-module ship from its stock variant when the game has it, else from its hull, then puts each module's loadout on (`setModuleVariant`). Every use of ShipJson gets it (character files, colony storage, fleet locks, fleet sharing); old records still load.
- **`JointCombat`**: the leader gives each module an id (streamed like a ship) and lists them, by station slot, in its station's `cship`. The view finds them on its station by slot (retrying each frame until they're there) and applies their state: hull, flux, shields, systems, weapons firing, armour, wrecking. A module isn't moved by the stream (its station carries it), and a `cgone` for one only forgets it. Asking again for a module's id gets its station announced again.

**Base bounties:** a pirate or Luddic Path base (or a mod's, built the same way) ends when its station fleet dies in a battle, and its bounty pays the player in that battle, on that game only. Everyone else's game kept the base, the station and the bounty.
- **`StationKills`** (a campaign listener): when a hidden market's station dies in a battle we were in, a `station` world event goes through the host to everyone. Every other game despawns that station as `OTHER`: the base's own intel then ends it as destroyed by someone else, removes the market, and pays nothing there. The bounty is paid once, on the winner's game. A notice says who destroyed it. If we're in a dialog with it, it waits for the dialog to close. Colonies' stations (not hidden) aren't touched; their own industry rebuilds them.
- Which bases have a bounty posted is the host's from section 62. A joint battle's bounty still goes to its leader.

**Not tested in a game yet.** To check: a joint battle against a station (the joiner sees the station and its modules, modules lose hull and blow up as on the leader's game; the joiner's log has "N modules of X in place"); destroy a base with a bounty, and on the others' games the base is gone with "X destroyed <base>. Its bounty went to them."

## 62. Pirate and Pather bases, and their bounties, from the host

Each game rolled its own bases (where, whose, how strong), grew them on its own, and posted its own bounties on them, so a bounty one player saw might not exist for another, and bases that appeared after a friend joined were in different places on each game.

- **`BaseSync` (`shareBases`, on by default).** The host sends its bases every 5 s when they change, and every 30 s anyway (`{"e":"world","w":"bases"}`): market id, kind and class, faction, system, name, orbit, tier, station, and the bounty on it (faction, reward, reputation, days).
- **On a friend's game**, once the host's list is in:
  - its own game makes no new bases: the vanilla base managers' timers are held, the player-related one's timeout too, and any mod's `BaseEventManager` named by its sector memory key in `hostOnlyEventManagers`;
  - its bases never post a bounty or grow on their own (their months counters are held);
  - a host base it lacks is built here, as the host's class if we have it (Nexerelin's `NexPirateBaseIntel`), in the host's orbit and under the host's name, with the host's station for a Pather base. It keeps the host's market id (`$multisector_hostBase`);
  - a base the host doesn't have ends here quietly;
  - each base's tier and bounty are the host's. A bounty posted on the host is announced here the game's own way (in comm range); one that ran out there runs out here.
- **`StationKills`** now names a base by the host's market id, so a base built from the host's ends everywhere too.
- The fields involved (bounty, tier, the months counters) aren't in the API; they're reached through method handles, as the battle view's capture bars are. If that ever fails, the log says so and each game keeps its own bases as before.
- **Still each game's own:** bases' raids (next: raids, expeditions and inspections from the host); a Pather base's station strength after it's built (set when built).

**Not tested in a game yet.** To check: with a friend connected, the friend's log has "bases follow the host's: N built here, M ended here"; on the host, use the console (or wait) for a new base and a bounty on one, and the friend gets the same base in the same place and the same bounty notice; destroying a base built that way on either game ends it on both.

## 63. Fix: a new vanilla character got no starting skill point or stipend

The game's new-game flow gives the starting skill point in its last step, when the tutorial is skipped (`ngcSkip`; the Spacer start and extended mode give it in their own last steps). The join dialog (`StartOptionsDialog`) stops before that step, since difficulty and tutorial are about making a new world, so a joining player's new vanilla character started at level 1 with no point. It now adds that point when it stops at the tutorial or difficulty choice and the game's flow isn't already done. Nexerelin's flow gives the point at its rank step, earlier, so it was never affected. Characters already made this way keep their missing point.

The same skipped step starts the Galatia Academy stipend (15,000 a month for about three years; not for the Spacer start). A friend's copy also takes the host's own stipend out (`HostLeftovers`), and keeps nothing between sessions. Now:
- a new vanilla character gets its own stipend (`Stipend`, a `GalatianAcademyStipend` that pays exactly as the game's);
- the character file carries its days left (`gaStipendDaysLeft`), and bringing the character in starts it again on the copy, after the host's is taken out;
- Nexerelin's starts never had one, so they don't get one.
Not handled: the Spacer start's debt (`SpacerObligation`) isn't given to a new Spacer character; characters made before this have no stipend.

## 64. Fix: fleets stuck as "<name> is already dealing with this fleet"

Reported: players couldn't fight in a system where someone else was or had been fighting; the game said another player was already dealing with the fleet. Two causes, both fixed. First, a leaked hold: The owner of a system's world (`FleetLocks`) holds a fleet for the player who asked for it, and lets go when their release or result comes, or after 20 minutes. If that never came (the player left or lost their connection, or their dialog ended some other way), the fleet stayed held, frozen in place, and everyone else asking for it was told the holder was dealing with it.

- **A hold ends by itself** when its holder has left the session, or has been back on the map for 15 s (they're done with it, whether or not their release arrived). The log says "letting go of <fleet>: <player> has left / is back on the map".
- **Only a battle still going counts:** a fleet whose battle is over is no longer refused as "in a battle".
- **Every refusal is logged on the owner's game** with its reason ("<player> asked for <fleet>: X holds it / we're talking to it / it's in our battle / it's in a battle between NPC fleets"), so a report can be traced.
- **The main cause: the whole system joined the owner's battle.** The owner's game keeps the system's NPC fleets moving while its player is in a dialog or fight (`keepWorldMoving`; also the fast-forward boost). The game itself never allows that: everything stops while its player is busy. So, over a long fight, every fleet whose AI wanted in flew over and joined the owner's battle, and each one was then refused to everyone else as "in our battle", with the owner's name. Now a fleet we move ourselves is taken straight back out of a battle our player is in (`advanceOutsideOurBattle`; logged once per fleet: "kept <fleet> out of our battle"). Only the fleets in the fight when it started take part, and everything else in the system stays free to fight.
- Still as before: when the fight starts, the game pulls in fleets within 500 of it (its normal rule for a player's encounter). Those are refused with the owner's name and a "Join their battle" option.

- **(0.1.57) Answered during the owner's own battle too.** Fleet requests were answered only by `NpcSync`, a campaign script, and campaign scripts stop while their player fights. So while a system's owner was in a battle, every other player there got "No answer. Try again in a moment." for any fleet, and couldn't fight anything in that system until it ended. `JointCombatHook` now answers them from the owner's battle (`NpcSync.answerLocksInCombat`). The fleets in that battle are still refused as "in our battle". Still true: while the owner fights, their system's other NPC fleets stand still for everyone, because the owner's campaign is stopped. They can be fought, but they don't move until the battle ends.
- **(0.1.57) Every fleet the game pulls in is claimed.** A player who isn't a system's owner used to claim only the fleet they clicked. The owner's stand-ins (mirrors) carry the game's "ignores other fleets" flag, so they never joined; but a driven stand-in (the player's own fleet, steered by the owner) could be pulled in unclaimed, its losses never reached the owner, and another player could fight it at the same time. Now the `Ask` dialog first asks for every owner fleet within the game's battle join range (`FleetLocks.requestNeighbours`, sent before the clicked fleet's claim so their answers arrive first). Each one granted is rebuilt as the owner's exact copy, the flag is lifted for the encounter, and its losses are reported like the rest (`takeNeighbours`). Each one refused (another player holds it, a mission target, hidden, no answer) gets the flag for the encounter, so the game leaves it out. The game's own pull (`pullInNearbyFleets`: range, sensors, `wantsToJoin`) still decides who joins; the mod drags nothing in. Every flag goes back to its own value when the dialog ends (`letBackIn`), and a refused or abandoned claim lets go of the nearby ones too (`dropNeighbours`).

## 65. Other players' battles shown on the map (`BattleView`)

Asked for: when a player fights, everyone else in the system should see it as the game shows a battle between NPC fleets. The fleets in it are drawn together, flashes go off over them, and nothing dwindles while it's shown: what the battle did comes only once it's over. No other NPC fleet joins it meanwhile (the game doesn't let any join a player's battle either).

- **What's in it.** The leader's "fight" message (every 2 s, `JointBattle.tellFight`) now lists each side of their battle: `{"p": player}` for their own fleet, `{"o": owner, "h": handle}` for an NPC fleet of the world shown there (`NpcSync.ownerHandleOf`). Fleets the other games can't know are left out: stations, other mods' fleets with no handle, other players' mission targets and Nexerelin war fleets. The players fighting with the leader (`with`) go on the leader's side.
- **When.** Once the leader is really fighting (a "fight" message with `live`, from combat), until their "fightover" or 7 s without word. Talking to a fleet shows nothing.
- **How.** Each watcher's game makes a real battle (`createBattle`, then `join` by side) with its own fleets for those: the leader's puppet, its copy of the owner's fleets (or, on the owner's game, the real ones), and the joiners' puppets. The game then does what it does for any battle: it draws the fleets in, flashes over them and shows them as "engaged in battle". Fleets in it aren't moved by our sync meanwhile (`NpcSync.follow`, and `FleetLocks.freeze` keeps the hold where it ends up); afterwards they go back to the owner's positions.
- **Nothing is decided here.** The game settles a battle between NPC fleets every so often (`Battle.doAutoresolveRound`, which asks the campaign plugins for an autoresolver). For a shown battle `NpcInteractionGuard.pickBattleAutoresolverPlugin` answers with no plugin at `HIGHEST`, so the round is skipped: no ships lost, no winner, no "battle occurred" reports. The leader's result arrives the usual way (`FleetLocks` result to the owner; the players' own fleets).
- **Nobody joins mid-battle.** Every frame, a fleet in a shown battle that we didn't put there is taken back out ("kept <fleet> out of <player>'s battle", once each). A fleet the leader's battle no longer has leaves it.
- **Clicking a fleet in it** gives "<leader> is dealing with <fleet> right now" with "Join their battle", never the game's own "join the ongoing battle" (that would fight our copies). Asking the owner for one gets the same answer (`FleetLocks`, "it's in <leader>'s battle").
- **Ending it:** `finish(NO_JOIN, false)`, so everyone just leaves: no winner, no "recently defeated", no stand-down orders. Taken down before every save (`NpcSync.releaseForSave`) and when the session ends; put back on the next frame if the fight is still on.
- Older versions send no sides, so they show nothing (everyone runs the same version anyway).
- **Known gap, not new:** when a friend starts a fight against the owner's fleet, the game also pulls in other fleets within 500 of it on the friend's game. Only the fleet they clicked is held and reported to the owner, so ships those extra fleets lose aren't taken off on the owner's game. They are shown in the battle here.

## 66. One sector story: shared progress, the world changes once, rewards for everyone

Asked for: the sector's big quests and events change the world once, without being repeated or redone, and the story is one story for every player. A host setting lets everyone else claim a finished story's final reward, from the players window (F6).

- **Shared progress (`StoryFlags`, `shareStoryProgress`, default on).** The game's story quests run on sector memory flags (`setStageOnGlobalFlag`). Flags starting with these prefixes are kept the same on every game:
  - Galatia Academy: `$ga`, `$GAATG`;
  - the Diktat: `$sd`, `$askonia`, `$sindrianDiktat`;
  - Luddic stories and A New Hope: `$bffi_`, `$lke_`, `$lpp_`, `$locr`, `$anh_`;
  - the planetkiller, Kanta and the Sword of Eventide: `$pk_`, `$affk_`, `$soe_`;
  - gate scanning: `$canScanGates`, `$numGatesScanned`.

  Each game scans them every 2 s and sends what it set or changed ("storyflags"). The host relays them and every game sets them. Values are booleans, numbers and strings, kept with their type. They are only ever set, never removed, so progress can't go back. A quest finished by anyone is finished for everyone, so the game doesn't offer it again. Every 60 s the host sends all of them, for anyone who missed some. Not shared: `$gatesActive` and `$playerCanUseGates`, which in the game mean "has a working Janus Device" (each player's own).
- **The world changes once (`WorldStory`).** Each big story has a "finished" flag:
  - At the Gates: `$gaATG_missionCompleted`;
  - Project Ziggurat: `$gaPZ_missionCompleted`;
  - Recover a Planetkiller: `$pk_missionCompleted`;
  - the Diktat's civil war: `$askoniaStandoffCompleted`.

  A game where one turns on sends "storydone", with what the world is like after it. The host keeps one marker per story in its save (`multisector_stories` in persistent data): who, when, the outcome, and who has had the reward.

  The first finish sets the marker. If the finish came from a friend, the host applies the outcome and tells everyone. Friends apply an outcome once: only stories finished since they joined, since their copy has the older ones already.

  A later finish changes nothing. That game is put back as the first left it (the host's guard too), and the player is counted as having had the reward. A finished flag that arrives with someone else's progress isn't counted as ours. A local finish waits 8 s for that before it's sent.
- **The civil war's outcome:** in Askonia, every world's faction, or decivilized; Sindria's and the others' military industries (high command, military base, patrol HQ); the war's flags (`$sdse_hectorWon` / `$sdse_achillesWon`, `$sindrianDiktatCollapsed`, `$cadenBlowsUpSindria`); the Diktat's, the reformers' and the Lion's Guard's relations with every NPC faction; and, if Achilles won, the Diktat's new look, the Lion's Guard ships and the gigacannon, as `SDResolution` does it. Factions change through `SDResolution.changeFaction` (the game's own: submarkets, station). A decivilized world isn't brought back.
- **Rewards for everyone (`shareStoryRewards`, host, default on).** The launcher's Host settings tab has a checkbox, written to the host settings file and read again every 10 s; it's also in `multisector.json`. The players window (F6) has a "Sector story" section: each finished story, who finished it and when, and **Claim <reward>** if you haven't had it. The rewards are:
  - At the Gates: the Janus Device;
  - Project Ziggurat: a Ziggurat (`ziggurat_Experimental`);
  - Recover a Planetkiller: the planetkiller item;
  - the civil war: none (the game gives none).

  A claim goes to the host ("storyclaim"), which checks the setting and whether that player has had it (by player name). It records the claim and sends the markers, and the claimer's game then gives the reward. With the setting off, the window says rewards are kept to whoever finished, and a waiting claim is dropped.
- **Whose place it is (`ZonePlanner.setStage`).** While a big event plays out on a player's game somewhere, that player owns that system whenever they're in it, before the usual first-arrival rule:
  - a player-targeted blockade or raid (any `GenericRaidFGI` with `isPlayerTargeted`, fleets spawned) in a system with their colony;
  - the civil war's standoff (`$askoniaStandoff` until `$askoniaStandoffCompleted`), in Askonia.

  Each game says it every 5 s ("stage"); a claim lapses after 20 s. When it ends, the player stays owner until they leave (no extra swap).

**Not tested in a game yet.** Known limits of this first version:
- A quest's intel only exists on the games that started it (or had it in their copy). Others' quest stages advance when they have the quest, but they don't get the quest itself.
- A stage's own actions (fleets spawned, a stage's reward) run on every game that has the quest, so both can happen more than once.
- Story state kept outside sector memory (a person's or a market's memory) isn't shared.
- Using the planetkiller isn't an outcome yet (it's in the game's dialog rules).
- A claim answered while the claimer was offline is recorded but not given.
- A big event's place is only run by its player while they're in it (sharing a system while away is still to do).

## 67. Checkpoints around every battle

Crashes happen most in battles, and the game can't save mid-battle. A friend's character (fleet, cargo, officers, credits, skills) used to be exported only when the host saved (every 10 minutes by default), on a manual save, at the Esc menu and when leaving. So a crash in battle could lose up to 10 minutes, not just the battle.

- **Before:** on the first frame of any campaign battle during a session, whether our own or our view of a friend's (`JointCombatHook`, not simulations or missions), `SessionGuard.battleStarting` exports the character as it goes in: "exported our character (before a battle)". That's the usual world file, which the character chooser uses next time, and it's sent to the host's save as usual (`CharacterVault`).
- **After:** on the first campaign frame after it, with the result applied ("a battle's result"), and again when back on the map, after salvage and recovery ("back on the map after a battle").
- A crash in battle now loses only that battle: rejoining brings the character back as it went in.
- **Not covered:** the host's own world. A crash on the host's game still loses everything since its last save; saving the world before every battle would take seconds each time, and the game won't save with a dialog open.

## 68. Fix: crash on full retreat after joining a battle already going on

hongs (4 Dec) joined an NPC battle in lmso's system (Raiders vs. a Mercantile Convoy, handed over by `FleetLocks.takeOverBattle`) and pressed full retreat. The game crashed: `CombatState.showFullRetreatDialog` reads our side's goal (`getPlayerFleetManager().getGoal()`), and it was null.

- **Why:** the game's fleet dialog clears both goals each time it lists its options. Only "Engage" sets them again. Joining a battle already going on goes straight to "continue into battle", so the battle's setup has no goals. The game patches them only afterwards (`backFromEngagement`'s "failsafe"), but full retreat needs them during the battle. This is the game's own gap, reached through our join of NPC battles.
- **Fix:** `GoalSafeFleetDialog` (and `multisector.nex.NexGoalSafeFleetDialog` for Nexerelin's dialog, loaded by name) fills in a missing goal right before "continue into battle", as the game's failsafe does: both sides attack. It's logged as "a battle was starting without goals".
- `NpcInteractionGuard.fleetDialog()` (the dialog after a lock is granted) now opens these. During a session, any fleet of our own world that's already in a battle opens through it too.
- The goal can't be set in combat itself: it's a private field with no setter, and the game blocks `java.lang.reflect` for mods.

## 69. Fix: monthly income short after time in menus (`EconomyCatchUp`)

A commission's 15,000 stipend paid random, smaller amounts. Colony income, upkeep and salaries were short the same way.

- **How the game pays a month:** in ten economy ticks. Each tick adds a tenth to the monthly report, and the month's end pays what was added. Ticks count time that passes on this game's own map (`ReachEconomyStepper.nextFrame(days)`), not the date.
- **What went wrong:** the shared clock moves the date forward instead whenever a player is in a menu, docked, catching up after one, or following someone's fast-forward (`ClockAccess.set`/`follow`). The ticks for that time never came, but the month still ended. So each month paid however many tenths happened on the map.
- **The fix:** before the date jumps forward, the days go into the stepper's own count (through method handles; `Economy.getStepper()` is public). Any tick they were due fires then (`doEndOfStepStuff`), up to the month's ninth. As in the game, the tenth and the payment come when the month changes. A tick fired this way reaches everything that listens for ticks. The economy's own recalculation waits for the next real tick.
- **Also:** a small correction back (under two days) no longer goes back past the start of the month. The game ends a month whenever the month it sees changes, backwards too, so that paid a second, smaller month.
- The log says "the date jumped N days: K economy tick(s) it skipped counted now".

**Not tested in a game yet.** To check: hold a commission, spend a good part of a month in markets or dialogs (or as a friend while the host fast-forwards), and the month's stipend is the full amount the commission screen shows.

- **(0.1.58) Docked time is paused for money too.** While a player is docked at a planet or station, their game is paused, so no supplies are used and nothing is repaired. Now no income or salaries are counted for that time either: the date's catch-up when the dialog closes (and any following steps while docked) skips the economy ticks (`Docking.takeDockedTime`). A month spent half docked pays and costs about half; the month still ends (and pays) on the shared date. Menus on the map, fleet dialogs and following the host's fast-forward still count. Asked for because early game felt too punishing and rushed: sitting in a market no longer costs salaries.
- **(0.1.59) Counted exactly, by days active (`DockedTime`).** Skipping ticks for docked time paid uneven tenths (a tick every three active days, the month's last always). Now every tick comes as the date passes again (0.1.56's catch-up), and the days docked are counted per month in the save (`multisector_docked_time`; a jump over a month's start carries the rest into the next). `DockedTime` is a `ListenerManager` economy listener, so its month end runs after `CoreScript.reportEconomyMonthEnd` has paid. It scales the paid report's time-based lines by the active share (1 - docked / days in the month), recomputes the total, and puts the credits (and debt) right as `CoreScript` would have with the new total. One-off lines stay whole: combat and jump pay, hazard pay, custom production, stockpiling, restocking, corruption, last month's debt, retirement. A message says how many days were docked and the difference. Fixed per-month lines (the Galatia Academy stipend, the spacer debt) scale too.
- **(0.1.60) Every paused state, not just docking.** Any time the player's own game stands still while the shared date goes on counts as paused: docked, any dialog (fleets too), battles (ours, joined, or watched; marked from `JointCombatHook`), menus and screens, and the map paused by us. Exception: a menu while our fleet is flying its course there (`Escort.flyingInMenu`, the keep-moving-in-menus option), since it really moves. `DockedTime.frame` (from `ClockSync`, paused too) marks paused frames; a date jump while paused, or right after (within 5 s, the catch-up), is counted (`takePausedTime`, which replaced `Docking.takeDockedTime`). Following the host's fast-forward on the map still counts as active. The month-end message now says "Paused X of Y days (docked, menus, battles)".

## 70. Joint battle rewards shared by damage, the game's own way (`JointShares`)

Before, a joint battle's loot, experience and bounties went to the leader alone, however much the joiners did.

- **The game's system:** when the player fights beside allied fleets, the game counts the hull damage each ship did to the enemy, by fleet points (`FleetEncounterContext.computeFPHullDamage`). The player's part of the total (`computePlayerContribFraction`) scales their experience, salvage, loot credits and reputation. It also sets the battle's involvement, which scales system and commission bounties. All of this applies only to a battle that started with allies (`getPlayerSideSnapshot().size() > 1`).
- **Leader:** a joiner's ships already fight as allies with no fleet in the battle, so the game counts their damage as the allies'. Now each joiner's fleet is added to the battle's list of fleets that started on the player's side. That list is the battle's own (`Battle.getSnapshotSideOne/Two`, a live list), and the only places that read it are this share and two dialog checks that also need allies still in the battle. So the leader gets the share the game gives any player fighting beside allies. The joiners' fleets come off the list once the battle is over.
- **Joiners:** the leader's game counts the same damage per joiner after each engagement (`reportPlayerEngagement`). Fighters with no fleet are shared among the joiners by their damage. Once the battle is over (the leader's dialog closed), each joiner gets a `share` message with their part:
  - experience as `gainXP` works it out (enemy losses by fleet points and captain level, ×500, the encounter's difficulty, `xpGainMult`);
  - for a won battle, loot credits as `generatePlayerLoot` works them out (salvage by fleet points × their part × `salvageValuePerFP` × the average credits fraction × their part again, as the game does).

  Their game adds it and says "Your part of X's battle (N% of the damage): ...". It's paid once per battle.
- **Not shared:** cargo loot (weapons, fighters, commodities) stays the leader's, cut to their share as the game does. Joiners recover enemy ships from the battle's wreckage (section on spoils) as before. Person bounties pay their full amount to the game that claims them, as the game does with allies. System and commission bounties are scaled for the leader; joiners don't get them yet.
- **No difficulty scaling:** the enemy isn't made stronger for more players.
- The leader's log has "X's fleet counts as an ally in this battle" and "the battle's rewards, by damage to the enemy: you N%, X M%". Each joiner's part is logged too.

**Not tested in a game yet.** To check: a joint battle where both players do damage. The leader's post-battle screen shows reduced salvage and experience (as with allies), and the joiner gets the notice with credits and experience.

## 71. Pause everywhere: Ctrl+Space (`PauseEverywhere`)

Before, Ctrl+Space paused the shared world only from inside a dialog or menu, and no pause ever stopped a battle.

- **The key:** Ctrl+Space, pressed by anyone, anywhere: the map, any dialog or menu, their own battle, a joint battle, or the view of a friend's battle. It pauses everything for everyone, or resumes it if it's already paused that way. Resuming any other way (the map's pause key) ends it too.
- **How:** the shared clock's pause gains a flag (`ClockState.EVERYWHERE`, 16). The host's clock sets it (`SharedClock.setPausedEverywhere`), and a friend asks for it with `PAUSE_REQUEST` value 2 (an older host takes that as a plain pause). Everything that follows the shared pause on the map already stops.
- **Battles:** these don't follow the clock. `JointCombatHook` calls `PauseEverywhere.combatFrame` in every battle during a session; it reads the key and shows who paused or resumed. (0.1.56–0.1.61 also held the battle paused while the flag was on; see below.)
- A pause from the map's own pause key is still a map pause: battles go on.

**Changed in 0.1.62: battles are never paused by it.** A battle under way (your own, a joint one, or the view of a friend's) goes on; the key still works from a battle, pausing or resuming the map for everyone, and the battle shows "<name> paused the map everywhere; this battle goes on".

## 72. Story quests tracked by the host, shown to everyone (`StoryQuests`, `SharedStoryIntel`)

Step 1 of making story quests a sector-wide event. Before, a player who never picked up a story quest got its progress (section 66) but saw nothing of it.

- **Which quests:** the ones the game marks as story missions (`BaseHubMission.setStoryMission`, the "Story" intel tag): the Galatia Academy chain, The Usurpers, Seven Sons and Supreme Executor, the Luddic stories, A New Hope, A Favor for Kanta, Recover a Planetkiller, Sword of Eventide, and mods' story missions built the same way.
- **Every game** looks at its own story quests every 5 s and tells the host when one starts or moves on (`storyquest`): its name, stage, next-step text, where it's happening (the quest's own map location), whether it's done or failed, and its icon.
- **The host keeps the record** in its save (`multisector_story_quests`): who started each quest and when, the furthest stage reached (stages are the quest's enum, so a player behind the others doesn't move it back), the last player to move it on, and done stays done. It sends the record to everyone (`storyquests`) when it changes and every minute.
- **Every player** gets a notice when someone begins one ("X began the story quest ... It's in your intel: anyone can take part"). Each quest also gets a story entry in their intel (`SharedStoryIntel`) showing who started it, the current step, where, and who moved it on last, with a map marker. A game that has the quest itself shows the game's own entry instead.
- Unchanged: progress itself is still the shared flags (`StoryFlags`), world changes still happen once (`WorldStory`), and rewards are still claimed from F6.

**Step 2, not built:** each game creates the real quest at the group's stage, so everyone has its dialog options and can do steps themselves. It goes one story line at a time, Galatia Academy first, after step 1 and the flags are tested.

**Not tested in a game yet.** To check: one player takes a story quest (for example at the Galatia Academy). The other gets the notice and an entry under Story in their intel, with a marker, and it updates as the first player moves on.

- **(0.1.58) Saves with quests already going.** Within 5 s of loading, the host's game reports every story quest in its intel, so quests begun before MultiSector (or before this feature) show up for everyone. Ones already over when first seen are recorded without a "began" notice. **A friend's copy of the host's save** holds the host's quests too: at the friend's first look those are noted (`fromSave`) and never reported by the friend, nor counted as "driven" by them, nor used to hide the shared entry. Before, every friend was recorded as taking part in (and last moving on) every quest the host had going, which gave them completion experience and driver priority in its system. Not tracked: story intel that isn't a hub mission (the Diktat's `SDDevastation`/`SDResolution` events, `PlanetaryShieldIntel`); the fleet log and tutorial are left out on purpose.
- **(0.1.58) Who started it, as a small tag.** In the intel list, a shared story entry ends with a small gray "by <name>" under its step. Its details also list everyone the host has down as taking part (who would get its completion experience), handy for checking participation. A game running the quest itself shows the game's own entry, which has no tag.

## 73. Any story quest's reward, for everyone to claim (`StoryRewards`)

Section 66 handled three rewards by name. Quests give rewards every which way: The Usurpers adds an Executor or a Lion's Guard Falcon from its own code depending on the choice, others use dialog scripts, and mods do as they like. So nothing hooks the giving; each game watches what the player gains during a story moment.

- **A story moment** is a story flag this game changed, or a story quest's stage moving with no other player's progress arriving at the time. Flags set by `StoryFlags` from another game are marked (`remoteFlag`), so a ship recovered while someone else's progress lands isn't counted.
- **Before and after:** each second on the map, the fleet's ships and the special items in cargo are noted. A dialog keeps the note from before it opened until it closes. When a story moment ends (its dialog closes, or on the map straight away), what was added is the reward:
  - new ships, copied exactly (`ShipJson.ship`: loadout, built-in and story mods);
  - special items (devices, blueprints and the like).

  Left out: credits, experience, reputation and contacts (each player's own); ordinary cargo; anything bought or taken from storage meanwhile (`reportPlayerMarketTransaction`); ships gained in a fleet encounter's dialog (recovered after a battle, not given); and the three rewards `WorldStory` gives by name.
- **Whose:** the story quest whose stage moved (its name), or else the story flag that changed ("A story event").
- **The host keeps one per quest stage** in its save (`multisector_story_rewards`), the first one reported. That has the finisher's choice in it: the ship they chose is the ship there is. Anyone else who got it from their own run is marked as having had it. Everyone gets a notice ("X got Executor from The Usurpers. Everyone can claim a copy in F6") and the list (`storyrewards`, on change and every minute).
- **F6, "Sector story":** "<Quest> gave <name> <reward>", with a Claim button. Same host setting as before (`shareStoryRewards`), once per player, checked by the host (`storyrewardclaim`). The claimer's game builds the copy: ships at full readiness and hull, items into cargo. Anything a mod they lack can't build is named.

**Not tested in a game yet.** To check: finish The Usurpers' ship choice on one game. Its log has "story reward here (The Usurpers): Executor ...", everyone gets the notice, and another player claims a copy in F6.

## 74. Completion experience for everyone who took part (`StoryQuests`)

The rule for a story quest:

| | Non-participants | Participants | Finisher |
|---|---|---|---|
| The big reward (F6 copy) | yes | yes | the original |
| Battle loot and experience | - | their share by damage (section 70) | their share |
| Completion experience | - | the finisher's amount | yes |
| Completion credits | - | - | yes |

- **Who took part** is in the host's quest record (`parts`):
  - everyone whose game had the quest (their `storyquest` reports);
  - everyone in a joint battle where one of the quest's games has it running in that system. The leader reports its joiners after paying their shares; a joiner reports its leader when its share arrives (`storyhelp`);
  - everyone in the quest's system when it completes (the host's view of where players are).
- **How much:** each game measures the experience it gained in the moment one of its story quests turned "Completed" (`StoryRewards`, before and after, as for item rewards) and tells the host (`storyxpgain`). It does that whether it finished the quest or the shared progress completed its copy. The quest's completion experience is the most any game got.
- **Paying:** 30 s after the first completion (so other copies can finish and report), each participant gets that amount less what their own copy gave them (`storyxp`, "<quest> is complete: N experience for taking part"). That's paid once (`paid` in the record), and a participant who's away is paid when they're back.
- Credits aren't touched: the finisher's, as the game pays them. A participant whose own copy of the quest completes gets that copy's own payout, as the game does.
- **Known limit:** if a quest completes in a battle's aftermath dialog, the measured amount includes that battle's experience.

**Not tested in a game yet.**

## 75. The story quest's driver runs its system (`StoryQuests.drivenHere`, `ZonePlanner` stage priority)

One player's game runs each system (`ZonePlanner`), normally the first there. A story quest's own fleets, ambushes and triggers exist only on the games that have it, so with someone else's game running the system they were replaced by that game's copy.

- **The driver:** a player in the system where one of their running story quests is happening (the quest's map location), who is the one moving it on: the host's record says they moved it last, or nobody has. Their game claims the system (stage priority 2, `"stage"` with `pri`), even if someone else got there first.
- **Ranking:** a big event around a player (an attack on their colony, the Askonia standoff) claims with priority 1. The closest claim runs the system; among equals, the first there. When the driver leaves or the quest moves elsewhere, the claim lapses and the system goes back to its usual owner.
- The log says "we're driving a story quest in <system>: our game runs it there".

**Not tested in a game yet.**

## 76. Players' relays and buoys stay theirs (`ColonySync.sharedFaction`, `ObjectiveGuard`), 0.2.3

**Reported (6 Dec):** in a system with a friend's colony, the friend's colour faction kept taking over the friend's own nav buoys and comm relays.

**Cause:** objectives were synced with their raw faction id. A relay the friend built is "player" on their game, so on the host's game it was "player" too, which there means the host. The friend's colony on the host's game belongs to their colour faction (`multisector_captain_N`). The game's patrol AI (`BaseAssignmentAI.checkObjectiveAction`) takes over any objective whose owner, even a friendly one, has no colony in the system. So the colour faction's patrols took the "host's" relay. The take-over then synced back to the friend as `multisector_captain_N`, which on their own game is someone else.

**Fix:**
- `WorldObjects` sends an objective's owner as `ColonySync.sharedFaction`: "player" or a player's colour faction becomes `"@name"`. NPC factions go as is. On arrival, `localFaction` turns `"@name"` back into "player" (it's us) or that player's colour faction. The host assigns one if needed; a friend that doesn't know the faction yet leaves an update alone and creates the object as neutral.
- `ObjectiveGuard` (an `ObjectiveEventListener`) undoes any take-over between players' factions ("player" and the colour factions), whichever way. Our own patrols ("player") would take a friend's relay the same way. A player taking one by hand, in the objective's own dialog, still can. It logs once per objective, since a patrol keeps trying.
- Repair: while scanning, an objective in our own colour faction on our own game becomes "player" again (`ColonySync.ownedBack`). This covers relays already taken over.

**Not tested in a game yet.** To check: a friend builds a relay in their colony's system; the host visits; it stays the friend's on both games. The log shows "tried to take over" rather than the relay changing hands.

## 77. One set of fleets for everyone: shared routes, the bucket, borrowing a busy driver's system (agreed direction, 6 Dec; not built)

Worked out with the user on 6 Dec. Nothing here is built yet. The order is at the end.

### The problems
- **A busy driver freezes the system.** One game runs each system (`ZonePlanner`). When that driver's campaign stops (battle, docked, a dialog, a menu, the map paused), their NPC fleets stop, and everyone following them sees a frozen system. This is the same for the host and for friends: every game keeps sending its last position, so the planner never moves the system on. A campaign day is about 10 s of real time, so a 3-minute battle is about 18 game days of nothing moving.
- **Each game rolls its own world.** The base game plans almost every routine fleet (patrols, traders, smugglers, pirate raiders, scavengers) as a *route*: a source market, a seed, and a timed schedule (`RouteManager`). A route only becomes a real fleet within 1.6 ly of the player. It turns back into a plan when it's over 4 ly away and unseen for 30+ days, or over 3 ly away and unseen for 60+ days. Routes from the save match on every game (a friend's copy starts with the host's). Every route made afterwards is rolled separately on each game. That's where the extra fleets and stand-ins come from.

### What the engine lets us change
Not the combat freeze: the whole campaign stops while a battle runs. Advancing fleets by hand from inside a battle (`SectorEntityToken.advance`) was considered and set aside, because it runs only part of the campaign and an NPC that engages someone mid-battle could crash the game. These, though, can be changed:
- `RouteManager`'s spawn and despawn distances (public statics, but shared with every mod);
- `RouteManager` itself: `getInstance()` reads it from sector memory, so a subclass placed there takes over;
- a fleet's id (`setId`) and `setNoAutoDespawn`;
- a route's source, market, seed, schedule and active fleet (getters, or `privateLookupIn`);
- each route's spawner (can be wrapped).

### Agreed design

**1. Ids from the route seed.** A fleet built from a route gets an id made from its route's source and seed. The same route gives the same fleet id on every game, and again after a respawn.

**2. Two kinds of route.**
- **World routes**, made per market or sector-wide regardless of players: military base patrols, trade, Nexerelin operations. Vanilla already caps them. The **host keeps the ledger**: friends' world-route managers are held, as base managers are now (`BaseSync`, `hostOnlyEventManagers`). The host sends each new route (source, seed, schedule, owning manager, custom data), and each game creates it with its own matching manager as the spawner. This isn't the host authoring everything. It makes the world have one set of routes instead of one per player. Mods' unknown route data falls back to the mod's manager running locally, as now.
- **Player-local spawns**, which exist because a player is near: roaming pirates and Pathers, scavengers, fleets aimed at one player (the Persean League blockade, pirate revenge fleets, a colony crisis's fleets, vengeance fleets), and mods' spawns around the player. The player's game **pushes them to the host**, which keeps track of them and passes them to everyone. They're tagged with who they belong to. If that player goes offline, the host lets them run out or carries them on (the war fleet code already spawns routes near other players).

**3. The bucket: a soft budget per area.** The host admits player-local spawns against a budget per area: a star system, or a cell about 2 ly across in hyperspace. One player in an area gets the vanilla amount. Each extra player in the same area adds about +50%, not +100%. Proposals over budget are dropped quietly. With few players the world is simply a little quieter. The numbers are a config setting and logged, to tune from sessions.

**4. A fleet stays the same fleet, whoever is near.** As in vanilla, a fleet made real by any player's proximity stays real while it's within *any* player's stick-around range. It only drops back to a plan when it's far from *all* players and unseen by all of them for the vanilla days. Its state (ships lost, position, orders) carries from whoever spawned it to whoever meets it next. A **state ledger per route** on the host holds the losses and last orders; whichever game spawns that route's fleet next applies it. That also stops a respawn from coming back at full strength, which vanilla allows.

**5. Who runs the real fleets: proximity.**
- In a system, the driver: first there, or a priority claim (a raid on their colony, a story quest they're driving, a crisis operation).
- In hyperspace, the nearest player or group driver (the current 2 ly / 2.75 ly rule).
- With nobody near, nobody runs it: the route ticks as a plan, the same on every game, since its schedule is time-based and the date is shared.
- A fleet moving from one player's area to another's is a hand-off of state, not a different fleet.

**6. Borrow and hand back, for a busy driver.**
- **Trigger:** the driver D's campaign is stopped (the paused-time check, `DockedTime.pausedNow`) for longer than a grace period: about 20 s in a battle, about 45 s docked, in dialogs or in menus. Each game reports "stopped" with its position.
- **Borrow:** the next player in line, B, runs the system. With items 1–2, B already has D's fleets with the same ids, so B's AI simply carries on. D's snapshot adds what B can't know: each fleet's full order list and the AI memory flags. Fleets B lacks become temporary pinned copies; scripted fleets stay held stand-ins. D's arrivals and launches due during the borrow happen on B from D's plans. B's own extra fleets in that system stay hidden and never interact.
- **During:** fights with borrowed fleets go through B; losses are recorded. Fleets in D's battle and D's special fleets (missions, story, crises) stay held. Borrowed fleets ignore D's puppet.
- **Hand back:** D is running again and asks. B keeps running until D has applied B's final record and confirmed; then the planner switches back. The record holds positions, orders, losses, destroyed fleets, fleets that left and where to, new fleets linked to D's routes, and each route's schedule progress. D writes it over its own world, which sat still meanwhile, so nothing needs reconciling. Positions jump behind D's screen change.
- **Safe fallbacks:** no snapshot means no borrow (frozen, as today). No record means D resumes its own state. A fleet with incomplete data stays held.
- **Edges:** B leaving or stopping too passes the borrow to the next player, or back to D early. While a hand back is pending, nobody can start a fight with a borrowed fleet. If D disconnects, B keeps the copies while it drives and drops them when it leaves.
- **Mod fleets**, classified at snapshot time: route-run (continued), fleet group operations (held; they're D's), plain assignment lists (continued from the copied orders), custom scripts (held).

**7. Colony crises.** A crisis runs on its owner's game only. While a crisis operation is active, the owner's game claims the attacked system wherever the owner is (top priority) and publishes its fleets, so friends can defend it. Stage broadcasts and per-player crisis intel are in 0.2.3.

### Order
1. **Logging first:** each game logs which managers create routes and how many, per area, to sort mods' managers into world and player-local before building.
2. **0.2.4a:** ids from the route seed; the host's ledger for world routes (vanilla types first); the per-route state ledger.
3. **0.2.4b:** the bucket for player-local spawns, with the per-area budget.
4. **0.2.5:** borrow and hand back; the crisis owner's game runs the attacked system.

## 78. Colony crises told to everyone; guarded places' losses shared (`Crises`, `SourceFleets`), 0.2.3

### Colony crises (`Crises`)
Each player's crisis meter (`HostileActivityEventIntel`, 600 points, a minor event at 300) runs on their own game and only counts their own colonies. Other players' colonies are their colour's faction there.
- **Carried over** in the character file (`"crisis":{"progress":n}`, same world only, as the commission). `HostLeftovers.clear` takes the host's meter out of a friend's fresh copy (set to 0) and calls off the host's player-targeted crisis operations there (`GenericRaidFGI.abort`). `ProfileApplier` then puts the friend's own points back (`Crises.startFrom`). Old character files have no meter: the friend starts at 0.
- **Told to everyone** (`{"e":"world","w":"crisis"}`, every 5 s check): the meter passing the minor event mark (with the factor adding most), a reset (a drop of over 100), and each player-targeted crisis operation's stage: assembling, on its way (with days to the target), at the target, over (succeeded, beaten back, called off). Shown on the other games as a chat line and map message in the player's colour (`Social.news`). What was already going on at load is kept quiet. Once a minute a quiet status goes too, shown in F6 under the player ("Colony crises: ...").
- **Not yet:** the Hegemony AI inspection isn't a fleet-group operation (it's its own intel), so it isn't announced yet; permanent crisis deals (Pather agreement, pirate king) aren't carried over; the "on X's behalf" bribe and the owner's game running the attacked system are section 77's.

### Guarded places' losses (`SourceFleets`)
**Reported (6 Dec):** players cleared a dangerous system; when the driver left, the last player there was suddenly surrounded by full-strength fleets.

**Cause:** fleets guarding a place (Remnant stations, and mods built on vanilla's `SourceBasedFleetManager`) are kept up to a number around their station, fewer for each lost lately (`destroyed`, wearing off one fleet per `respawnDelay` days). Each game had its own count and its own fleets. A follower's game spawned a full set near the station, hidden while it followed the driver. When the driver left, the follower became the driver and its hidden fleets came back at full count.

**Fix:**
- Every 3 s each game compares its managers' `destroyed` (read and written through `privateLookupIn`) with what everyone last heard, keyed by the station's entity id. Higher (fleets lost here) goes to everyone (`"w":"srcfleets"`, with the game time), and every game raises its own count to it, worn off for the days since. The wearing off runs on every game with the shared date.
- Before a follower gets its hidden fleets back (`NpcSync.releaseAll`), `SourceFleets.trimHidden` removes, unseen, those from a guarded place over what it may have now (as the manager works it out: closeness, minus every game's losses). Logged: "<station>: N of our hidden fleets removed before showing ours".
- Not covered: route fleets (pirate base patrols and the like; section 77), and managers not built on `SourceBasedFleetManager` (Underworld's Cabal uses `DisposableFleetManager`).

**Not tested in a game yet.** To check: two players at a Remnant station, the driver kills fleets, the follower's log shows "fleets lost at ... on another game", the driver leaves, and the follower's log shows the trim, with no armada. And: a friend with colonies sees "Colony crises: ..." for the host in F6, and a crisis stage message.

## 79. Route census and route ids (`RouteCensus`, `RouteIds`), after 0.2.3 (not released yet)

The first two steps of section 77.

**Census (logging only).** In a session, a minute after load and then every 5 minutes, each game logs lines starting "[MultiSector] census:":
- every route by the class that spawns it: total, made real, new since last count, in our place;
- the routes in our place one by one: spawner, source, faction, seed, plan or real (with the fleet's name and id);
- the fleets in our place that no route accounts for, by fleet type and faction (stations marked);
- the guarded-place (`SourceBasedFleetManager`) and disposable (`DisposableFleetManager`) managers running, by class.

This sorts the mods' managers into world routes and player-local spawns before the host's ledger is built.

**Route ids.** Each fleet made from a route gets the id `msr_` + a hash of its route's source and seed. The game picks a random id otherwise. So the same route makes the same fleet id on every game, and again after a respawn. A follower then steers its own copy (`NpcSync.adopt`, same id in the same place) instead of hiding it behind a stand-in. Stamped by `NpcSync` each frame before anything is published. Skipped: fleets in a battle, held for another player, or important to a mission, and a second fleet for the same route in the same place (logged). Routes made after a save was copied are still rolled separately on each game, so their seeds differ until the host's ledger (next step).

**Not tested in a game yet.** To check: the census lines in each player's log after 5 minutes; "goes by its route's id" lines; with two players in a system, fewer stand-ins for patrols that came with the save.

**Also in 0.2.4:**
- **"The host ended the session" only on a real end.** A friend's game took any host order with `"end"` or `"gone"` anywhere in it as the end (a save named so would have done it). Now only an order of that kind counts (`Session.orderKind`). The host ends with a goodbye (`BYE`) as a rule.
- **A closing game says so** (`ShutdownNote`, installed at application load): "[MultiSector] the game is closing (state, session)". A log that ends without it ended in a native crash or a kill: look for `hs_err_pid*.log` in the Starsector folder. Any exception that ends a thread uncaught is logged with the thread's name before the game's own handler runs. If the game doesn't allow it, the log says "can't watch for the game closing" and nothing else changes.

## 80. Anyone can face a story quest's fleet (`StoryQuests.storyPart`), 0.2.6

**Reported (6 Dec, The Usurpers in Askonia, lmso driving):** green clicked the Diktat patrol and was told it was lmso's mission target, only lmso could deal with it. Afterwards lmso's game showed a second patrol, "green's mission target, in battle with them", that never went away.

- **Why:** a friend's world is a copy of the host's save, so it has the host's story quests too. Arriving in Askonia, green's game spawned its own copy of the quest's patrol. `MissionTargets` counts any fleet made important after load as that player's own mission, so it published green's copy to everyone as green's target. The driver's real patrol was likewise refused to everyone else as the driver's mission target.
- **Now:** a fleet important for a story quest (`Tags.INTEL_STORY`, by the quest's reason) is nobody's own mission target. On a game following someone else's world there, it's hidden like any other local fleet, so there's one patrol: the one on the game running the place (normally the driver's, section 75).
- **Carrying the story:** whoever engages it gets the usual lock and fights its exact copy, which now carries its part in the quest (`"story"` in the copy): the defeat triggers, its memory values, and its quest refs by quest id, pointed at the fighter's own copy of the quest. Winning fires the quest's rules on the fighter's game, and the story flags reach everyone (`StoryFlags`), the driver's game included. The driver's fleet is then removed as for any lock (`despawn(OTHER)`).
- The log says "<fleet> is part of the story quest <id>: N defeat trigger(s), N quest ref(s)".
- **Limit:** a quest that moves on from the fleet's despawn itself, rather than from its defeat rules and flags, still only moves on where it was beaten. A player without the quest (joined before it began, on an old copy) moves nothing on by beating it.

**Not tested in a game yet.**

## 81. Every friend's progress checked by the host when they rejoin (`Ledger`), after 0.2.7_2

**Why:** a friend's world is a fresh copy of the host's save on every join, and their progress has to be put back into it: the character file, their colonies as the host keeps them (section 34), the crisis meter (section 78), contacts and blueprints (`WorldBound`), and so on. Each piece that's missed is lost silently, and the host could only find out from the friend's log. For a long game this has to be checked every time.

**Built only from what already reaches the host** (reworked before release: the first version had friends collect and send a summary of their own, duplicating these). So it checks the real restore paths, with one source for each fact and no extra traffic:
- **the character file** (`CharacterVault`, sent every 30 s when it changes, and again on every new connection): character name, level, story points, credits, ships, officers and their levels, AI cores and special items carried, standing with each faction in the Factions list, where the fleet is, the crisis meter;
- **the colony reports** (`ColonySync`, the record the host keeps on each colony, `ColonySync.keptFor`): size, buildings built and being built, build queue, storage stacks and stored ships, stockpile kinds, comm directory people, administrator, AI cores, items and improvements in buildings, free port, hazard pay;
- **the world-bound record** (`WorldBound.recordOf`): contacts by name, blueprints known (ships, weapons, fighters, hullmods);
- the player's faction name (`ColonySync.factionOfPlayer`).

Each receiver notes when a record arrived (`Ledger.noteCharacter`, `noteColonies`, `noteRecord`). Not checked: skills and storage at other markets (right in testing), story progress (the host's, section 66), missions and debt (in none of the records).

- **Kept** in the host's save (`multisector_ledger`, by player name): what the host had for them, updated only from records their game has sent since joining, read only when a record arrived (character files are big). Logged as "ledger <player>: ..." when it changes.
- **Join check**, on the host, every 15 s for each friend on: what the host had when they joined is the one to compare with.
  - **Check 1:** once a fresh character file has come since joining and a minute has passed. Character, level, ships, officers and their levels, story points, credits beyond 5% and 10k, AI cores, special items, standing moved more than 5 points, the fleet in another place or more than 2000 away.
  - **Check 2,** five minutes in: what comes back late. Crisis meter more than 20 lower, faction name, and the colonies (gone or new, size, buildings, queue, storage, stored ships, stockpile by more than 2 kinds, comm directory, administrator, AI cores, items, improvements, free port, hazard pay), but only if their game has sent a colony report since joining: otherwise the host's record is still the one from before, and the check says "nothing new from their game yet for: colonies".
  - **Contacts and blueprints** are compared once, at the first check after their record has come since joining.
  - Differences are logged as a warning, "join check N <player>: not as they left it: ...", and said in the host's chat. All kept: "join check N <player>: all as they left it (...)".
- Nothing is changed by it: it only tells. Fixes come from what it reports.
- **Limit:** what changed in the last seconds before a friend left (after their last record) isn't in it. The first join on this build has nothing to compare with.

**Not tested in a game yet.**

## 82. Routes catch up when the date jumps (`RouteCatchUp`), after 0.2.7_3

The first step of the route plan ([plan-route-occupation.md](plan-route-occupation.md), "Agreed 8–10 Dec").

**The problem.** A route's schedule moves by the time its game advances: `RouteManager.advance(amount)` turns each frame into days and `advanceRoutes(days)` adds them to the route's current leg. The date doesn't come into it. The shared clock jumps a game's date instead of running it while its player is in a battle, a menu or docked (`ClockAccess.set` and `follow`), so every jump left that game's routes behind: the host's by the length of each of its battles, each friend's by a different amount. The same route ended up at a different point of its schedule on each game.

**The fix.** Wherever the economy is given skipped days (`EconomyCatchUp.skipped`), the routes are too: `advanceRoutes` (protected, through `privateLookupIn`) is called in steps of 0.1 day, like frames, at most 600 steps a jump. Nothing is spawned or despawned there: the next real frame does that, as the game would.
- **Routes with a real fleet** are put back as they were (leg and its elapsed days): the fleet's own AI moves those along, and it didn't move.
- **On a friend's game, Nexerelin's war operations** keep their delay: they're the host's, held back here a day at a time (`NexBridge`), and counting the jump off the delay would release them.
- Logged for jumps of half a day or more: "the date jumped N days: M routes moved on by it (K ended); J with a fleet out and H held for the host left as they were".
- Config `routesCatchUp` (on). Off: routes pick up where they were, as before.

**Not tested in a game yet.** To verify: that the game doesn't advance routes in menus itself (then menu time would count twice; the census's route positions before and after a menu will show it).

**Frame rate (after 0.2.8_4):** in a menu or docked, the date follows the shared clock a small step every frame (`ClockAccess.follow`). Each step used to run the route catch-up too, a full pass over every route in the sector, so friends lost frame rate in refit and other menus. Route time is now saved up and given to the routes once a day of it has built up, and whenever the orbits are settled (back on the map, or a bigger date jump).

## 83. Finished missions, production contracts, deliveries and bounties kept over a rejoin (`MissionsKept`, `KeptContract`), after 0.2.8

Reported: a friend's colony supply contract (the game's commodity production contract: produce an amount of one commodity, then paid monthly for 5 years) was gone after they rejoined. A friend's missions live only in their copy; the next copy doesn't have them, and `HostLeftovers` takes every production contract off the economy on a fresh copy (the host's mustn't pay friends).

Both travel in the friend's world-bound record (section 36), next to contacts and blueprints:
- **"done": what they've finished.** The game remembers it as numbers and flags, so that's what's kept, by the highest value seen:
  - sector memory: `$<mission>_missionCompleted` (one-time missions) and `$<bounty>_numCompleted` (how many of a bounty type), story flags left to `StoryFlags`;
  - each contact's memory: the same `_numCompleted` counts;
  - each contact's mission list (`BaseMissionHub.creators`, read through a var handle): completed and failed per mission type.

  On a fresh copy they're set back (only ever raised), after the contacts come back; the list is filled from the specs first (`updateMissionCreatorsFromSpecs`). A contact who isn't in this copy keeps theirs in the record for later. So one-time missions aren't offered again and contacts carry on where they were.
- **"contracts": production contracts.** The friend's own (still listening to the economy, so not the host's) in waiting or paying, with commodity, amount, monthly pay, months left, days left to start (waiting), and the contact's name. On a fresh copy each becomes a `KeptContract`: an intel entry (Missions, Accepted) that pays the same each month in the colonies' part of the report, counts the months down at every month's end as the game's does, starts paying once a colony produces the amount, and ends (complete, or ran out of time) with a chat line. The game's own mission object can't be rebuilt (it holds the copy's exact objects), so this stands in with the same terms.
- **"missions": deliveries and bounties** (`KeptMission`). A bar delivery, a procurement or a smuggling run: commodity, amount, destination market, reward (a bar delivery's escrow included), deadline. A contact's custom bounty (`BaseCustomBounty`, not stations): its target fleet exactly (`FleetLocks.exactCopy`: ships, loadouts, captains, damage), its id, where it was, the target's id, reward, deadline. Only missions taken on this copy count (anything in the copy before our record went in is the host's). On a fresh copy a delivery pays when they open the destination's market with the goods (taken from cargo); a bounty's fleet is made again where it was (mission-important, ignoring other fleets as the game's do) and pays when its target no longer commands the flagship after a battle they were in (joint battles too). Both run out at the deadline. Deadlines are kept as dates (days since the epoch) and a bounty's ships only again after it loses some, so the record stays the same while time passes and isn't sent again for nothing. The contact's reputation reward isn't given by the stand-in.
- **"production": the custom production queue.** What's ordered (type, blueprint, amount), the value carried to next month and the gathering point; put back on a fresh copy if its queue is empty (the host's was cleared by `HostLeftovers`). Not how far along an order is: the game builds a month's worth at the month's end. **Gathering point fixed:** a fresh copy kept the host's gathering point, usually the host's colony, which has no storage on a friend's game, so `CoreScript.doCustomProduction` silently built and charged nothing. Now, every time the record is built, a gathering point with no storage is moved to the friend's largest colony (logged, and a chat line if they have orders). Logged with the rest: "..., N custom production orders".
- **Other missions in progress aren't kept.** The Esc menu on a friend's copy now also says which of theirs would be lost by leaving (missions taken since their record went in). A crash loses them too.
- Logged: "missions kept: N finished-mission records, M contacts' counts, K production contracts".

## Still to do (roadmap)

Kept here so they aren't lost between test rounds:

- **World postings and players' own missions (agreed design; steps 1 and 2 built in 0.1.22, step 3 for contacts and blueprints).**
  1. Person bounties from the host, sent at once and fightable anywhere: done (section 36). Still to check in a test: a friend claiming one, the host claiming one, one timing out, a friend joining late (asks for the fleets).
  2. **Players' missions (bar, contacts, mission board) stay their own**, made and run on their game, but their targets are shown on every game. This matters because of system ownership: whoever owns the system shows their world, and a mission's target only exists on the game whose mission spawned it. Built in 0.1.22 (section 36, `MissionTargets`): the owner's game keeps it, and sends it to the others there when someone else owns the system, so everyone sees it, and others can join its owner's battle with it but not fight it alone ("This is X's mission target"). Still to do: "X's mission: ..." under the Players tag; on a friend's copy, the host's missions that came with the save still run (they're the host's, and should end there once missions are world-bound, step 3). Whoever finishes the objective, the owner's game completes it and pays; the owner can share through `PlayerTalk`'s escrowed offers. The host's own missions count the same way.
  3. **World-bound progress kept in the host's save.** Contacts and learned blueprints built in 0.1.22 (section 36, `WorldBound`); missions, story flags, standing and position still to do, on the same record. The character file splits in two. Portable, on the friend's PC as now: skills, level, story points, fleet, officers, AI cores, credits, cargo. World-bound, kept by the host: missions, contacts, learned blueprints, story flags, and (moved there) standing and fleet position. Each friend's game sends its record whenever it changes (checked every few seconds, not only at save time: the host saves before telling friends to). The host keeps it in the save's persistent data, by player name, so a rewind rewinds everyone and nothing extra is sent on join; a fresh copy applies the friend's own entry. Missions go as records (spec id and class, seed, giver, market, target ids, stage, the flags they set, the target fleet's exact copy) rebuilt from their spec: the game's own missions reliably, other mods' best effort (dropped, and the player told, if they can't be rebuilt). Progress made offline in an old copy doesn't carry over, and the game says so. Contacts go as the whole person (name, portrait, gender, rank, post, faction, importance, tags, standing with you) and the market they're at, not just an id: a contact made from a bar stranger was generated on the friend's own game and doesn't exist in the host's world. The friend's game recreates them, places them back at their market (people, comm directory, important people) and rebuilds the `ContactIntel` with its state. A contact whose market is gone is kept in the record unapplied, never dropped by a later send.
     **Integrity:** each record carries a format version, the player, the world seed, a sequence number and a checksum. The host answers with the sequence and checksum, and the friend's game sends again until it does. An older sequence never replaces a newer one. A record is applied only to its own world seed. On load it's checked and parsed whole before anything is applied (all or nothing, and the player is told why if not). The host also writes a readable backup to `saves/common`, never loaded, for recovery by hand.
  4. **Passing a contract:** the owner's game sends the mission's record to another player, whose game rebuilds it, and the owner's ends.

- **One set of fleets for everyone (section 77, agreed 6 Dec):** route logging and ids from the route seed built (section 79, not released). Next: the host's route ledger and per-route state ledger (0.2.4a), the bucket for player-local spawns (0.2.4b), then borrow and hand back for a busy driver, and the crisis owner's game running the attacked system (0.2.5). Routes catch up on date jumps: built (section 82, 0.2.8). Next, agreed 10 Dec: the host owns the routes (first-meeting fleet record, friends hold their route-making managers, drift check) in 0.2.9a, the deputy during host battles in 0.2.9b, write-back, route occupation and AI option A in 0.2.10 ([plan-route-occupation.md](plan-route-occupation.md)).
- **Colony crises:** meter carryover, the host's meter out of fresh copies, and stage broadcasts with the F6 line are built (section 78, 0.2.3). Still to do: the Hegemony AI inspection announced; permanent crisis deals carried over; a per-player crisis intel under the Players tag; bribing or fighting another player's inspection on their behalf (section 77).
- **NPC factions' own activity:** Nexerelin's part is the host's from 0.1.18 (phase 1, section 35). Pirate and Pather bases and their bounties are the host's from section 62. Still each game's own: the vanilla game's raids and expeditions, inspections, and commodity events (next, in that order).
- **Nexerelin phase 2: built, not yet tested** (section 39). All three parts are in: war fleets near every player and fightable by anyone, NPC markets' state from the host, and a friend's raids, bombardments and agents going up to it.
  - **Left over:**
    - claiming a war fleet that's already in a battle on the host's game;
    - stand-ins coming after a friend;
    - rebellions a friend's agent starts;
    - raids' effect on stocks.
  - **Test:**
    1. With the host far away, a friend goes near a Nexerelin invasion. The host's log says "showing <fleet> (Nexerelin) to the players near it", and the friend's says "showing the host's war fleet".
    2. The friend fights it. The host's log has "<friend>'s battle with <fleet>: N ships lost" and "<fleet>'s operation is at N% strength after a player's battle".
    3. Beating every fleet makes the invasion fail on the host's intel, and on the friend's mirror of it.
    4. A friend raids an NPC market. Their log says "we hit <market> ...", and the host's says "<friend> hit <market> on their game". Then every game shows the market's disruption.
    5. A pirate raid on a friend's own copy is *not* sent up.
- **Nexerelin phase 3 (on hold):**
  - Nexerelin diplomacy for players' factions run on the host, each change sent to the owner (a setting);
  - alliances with players;
  - friends sending marines to Nexerelin's ground battles.
- **Market ownership** (Nexerelin invasions, and any mod that moves markets) isn't shared. A safe ownership change needs Nexerelin's own transfer code. **Player colonies:** first step done in 0.1.16 (section 33: owners, each player's colonies as their own faction on the other games, visiting and trading, the host deciding takeovers, the owner's colony kept in the host's world). 0.1.17 (section 34) carries everything else about a colony (admin, hazard pay, growth, construction, queue, disruption, unrest, conditions, the friend's faction name and flag and hired admins), makes the host's game the only place a player colony can be invaded, and sends raids and bombardments there to the owner. Still to do: trading at another player's colony against the owner's own stock rather than the host's copy; NPC raids from the owner's own game counting alongside the host's (needs the NPC activity item above).
- **NPC battles a friend joins** keep fighting on the owner's game meanwhile, so both games can wear down the same fleets. Pausing the owner's copy of the battle needs a way to hold its autoresolve.
- **Joint battle view:** the joiner's ship answers one ping late (no local prediction). Objectives, systems of every kind, armour damage marks, muzzle flashes and fire sounds are shown from section 58 (untested). Hit-driven effects (thorn shots) can differ, since view ships take no damage. Drones and fighters in the view are its own (cosmetic). A mod system that only works for the player's own ship does nothing for a joiner on the leader's game.
- **Friends' characters in the host's save** (agreed design, not built): every player's character stored inside the host's save at each shared save, dormant unless hosting, so a rewind rewinds everyone and a friend can recover theirs from the host.
- **Fast-forward from a friend** (`friendsCanFastForward`, off by default) moves the host's fleets and date, not the host's whole simulation; the host's own fast-forward key can't be pressed for them. A friend not holding fast-forward while the host does moves their own fleet at normal speed.
- **Friends' storage not yet tested (0.1.25):** a friend stores cargo and a ship at a market they paid to open and at an abandoned station, waits 10 s, the host saves; next session (fresh copy, F8) both are back and the host's things aren't there. The friend's log says "applied our progress record (...): ... N storages filled", the host's "kept X's contacts, blueprints and storage".
- **Host's income on friends' copies not yet tested (0.1.25):** mid-month, with the host's colonies earning, a friend gets a fresh copy. Their log says "the host's money matters taken out of this copy: [income reports, ...]". The Income tab (command screen) shows none of the host's colonies or crew wages. At the month's end the friend is paid only their own colonies' income, minus their own fleet's costs. The host's income is unchanged.
- **A friend's own money matters, still lost between sessions** (they live in the copy, not the host's save; for `WorldBound`, step 3):
  - **Their colonies' income for part of a month:** paid only if they're on at the month's end, and only for the days they were on. Their colonies earn nothing while they're away, since the host's game doesn't count a friend's colony as anyone's. Carrying the month's net on the record risks paying it twice if the host doesn't save after the month ends, so it isn't done yet.
  - **Their commission**, Persean League membership or Diktat accord, and **Nexerelin agents** (custom production orders are kept from section 83).
  - **Their standing with factions**, and Nexerelin's alignment (the faction you're counted with), are still the host's on the copy. This is standing, as listed in step 3.
- **Other colony-related things of the host's on a friend's copy, not yet handled:** a Coronal Hypershunt or Cryosleeper the host activated is the `player` faction's on the copy, so it helps the friend's colonies in range. Pirate bases and Pather cells treat the friend as the host was (paid off, or not). The host's missions still run there (step 3). A colony crisis (hostile activity) is worked out again from the friend's own colonies, so it doesn't carry over.
- **Respawn choices not yet tested:** a friend losing every ship, then each choice once (closest player's system, with that player in a system and in hyperspace; a faction's system; own colony), and once while reconnecting. If it goes wrong again, their `starsector.log` has a "fleet lost:" line saying which respawn ran.
- **Recovery Corp not yet tested:**
  1. After a wipe, the log says "fleet wiped out: N ships lost", "Recovery Corp: the wreck's cargo from before the battle" and "Recovery Corp took ...". The tab has the fuel, supplies, weapons, goods and crew the fleet had going in (0.1.25).
  2. The agent is at a bar, and hiring them works.
  3. The tab shows at a market: cargo in the trade screen, ships with one more d-mod in the fleet screen, priced at 150%, and selling is refused.
  4. The tab is gone after leaving the market and after a save and reload, and the hold is still there after reloading.
  5. Buying while connected sends nothing to the host.
- **Recovery Corp ship prices by fleet points** (asked for, not built): a shop tab can only set one tariff for everything in it, so ships cost the game's own price (their hull value, lowered by each d-mod) plus 50%. A price based on fleet points would need a custom buy dialog from the agent instead of the tab.
- **Restore character sometimes fails** (0.2.4 test): the launcher says it wasn't restored, though it mostly works. Need the exact message, which shows in the launcher, not the game log. Guess: the character file is locked while the game is running.
- **The updater:** not yet confirmed by a test report (0.1.2 is installed here; it isn't known whether by the button or by hand).
- **Mod updates beyond MultiSector:** the launcher can match which mods are enabled, but can't install a mod the host has and the friend doesn't.

**Fix (0.1.62): paused days missed some months.** Paused days were filed under a month's name and looked up by the ended month's name at its end. A friend's date is nudged to the host's, sometimes back across a month's start, so some months' days sat under another name: no correction and no message that month (seen about every other month on both friends' logs). Now it's a running count since the last month's end (`days`), with what a pause carries past the next month's start in `next`; every month's end logs "month's end: N days paused last month". A friend's fresh copy also started with the host's count; `HostLeftovers` clears it now.

### Test results (5 Dec, players' report)

- **Works:** quicksave/quickload keys and the main-menu label (section 52); the updater (error messages not seen yet); friends' homeworlds (59); fleet moving in menus, at least docking (60); friends' storage (0.1.25); the host's income taken out of friends' copies (0.1.25); respawn choices; Recovery Corp; paused-time proration, at least its message (0.1.59/0.1.60); commission stipend after menus (69).
- **Probably works, not confirmed:** pirate and Pather bases from the host (62). Story quests already in the host's save show on every game (0.1.58).
- **The host loading an older save (48):** not tested; joining a different save is refused now, which covers most of it.
- **A character picked on a new PC, or one already in use (48):** not tested; everyone gets straight into their own character so far.
- **Battle view effects (58), partly:** works for most ships. **Bug:** the Apex Aizawa's (relic dreadnought, `apex_ins_capital`) missiles (`apex_ins_missile`, Apex's own missile AI) don't show on the joiner's view, though they still hit. 0.1.62: the view made shots only by the weapon (`spawnProjectile` with the weapon id) and showed nothing, silently, when that failed; now it tries the weapon's projectile or missile spec next (`showShot`), and logs once per weapon which way worked, or why neither did. Cause not confirmed: check the joiner's log for "battle view: ... apex_ins_missile".
- **"Charged several times" / message missing (69/0.1.59):** one charge per month end in the logs, but the paused-time correction was skipped about every other month (fixed in 0.1.62, above).
- **Not tested:** several fleets in a friend's battle and locks answered in combat (0.1.57); the "by" label on story quests (0.1.58); crash logs (0.1.61, a "Fatal: null" may still occur); commission carried over and Ctrl+Space not pausing battles (0.1.62); "Restore character..." (48); stations in the battle view (61); person bounties from the host (36); rewards by damage (70); the shared story and its quests, rewards, experience and driver (66, 72-75); Nexerelin phase 2 (39).

### Still to confirm in a game (as of 0.2.1, 6 Dec)

The list to test from; items leave it once a test report confirms them.

- **0.2.1:** commission carried over (and standing unchanged); Ctrl+Space leaves battles running; the paused-time correction every month; the Aizawa's missiles on the joiner's view.
- **Earlier releases:** extra fleets claimed in a friend's battle; engaging NPC fleets in a system whose owner is in battle (0.1.57); the story quest "by" label (0.1.58); crash logs, and whether "Fatal: null" still happens (0.1.61).
- **Characters and saves:** a character already in use refused, and a character picked on a new PC; "Restore character..."; the host loading an older save; the updater's error messages.
- **World:** pirate and Pather bases following the host's; the host's person bounties (claimed by a friend or the host, timed out, joining late).
- **Joint battles:** stations and their modules; rewards shared by damage.
- **Story:** the shared sector story, quests shown to everyone, rewards to claim, completion experience, the quest's driver running its system.
- **Nexerelin:** war fleets near friends, fought, invasions failing, friends' raids reaching the host.
- **Partly:** the fleet moving in menus (docking confirmed; Esc and F8 not).

### Pitched for 0.1.3 (agreed to note, not built)

Suggested first: 1, 2, 3, 4 and 7; then 8 (above, friends' characters in the host's save) and 5. Done in 0.1.5: 2 (automatic), 3, 4, 6 (the network part), 8 and 9. Next (0.1.6): friends' characters in the host's save, the desync check, installing mods from the host. Then the shared simulation: NPC faction activity, market ownership and colonies, NPC battles a friend joins.

Protecting the campaign and catching bugs:

1. **Rolling backups of the host's save:** the launcher copies the save folder each time hosting starts, keeps the last 5, and offers a restore button.
2. **"Send my log to the host":** a launcher button sends a friend's `starsector.log` over the lobby link, saved next to the host's, so crashes on a friend's PC can be read.
3. **Mod versions, not just mod ids:** the join check compares only which mods are enabled (`GameInstall.installedMods` reads ids and names). Compare each mod's `version` from `mod_info.json` and warn on a mismatch (Nexerelin especially).
4. **Salvage locks:** two players salvaging the same derelict, cache or debris at the same moment both get the loot. Claim world objects through the same lock channel as fleets (`FleetLocks`) while their dialog is open. (Also covers a derelict left by vanilla after a joint battle being claimed as well as recovered from the leader's leftovers.)
5. **Desync check:** every minute or so each friend compares a small fingerprint with the host's (date, fleets in the system, market stock hashes, world objects). On drift, say so and offer the fresh copy. Today only a new world id (the host loading a save) prompts it.
6. **Dropout and soak tests (no game needed):** leader or joiner dropping mid-battle, a lock holder disconnecting, and an hour-long three-session run for leaks and stuck states.

Flow and fun:

7. **Rewards for helping:** done in 0.1.56 by the game's own ally share (section 70). Still open: cargo loot (weapons, fighters, commodities) for joiners, and system or commission bounties paid on a joiner's own game.
8. **Map pings:** Alt+click on the map marks a spot everyone sees for 30 s, with the player's name.
9. **In-game chat:** none yet. A text line in the Multiplayer window; messages shown as notices.
10. **"While you were away":** on joining, a short summary since your last session (days passed, raids, big battles), from the world events.
11. **Story and gate state:** first version in section 66 (shared story flags, outcomes once, rewards for everyone). Still to do: quest intel on every game, stage actions running once, the planetkiller's use, an event's system run by its player while they're away.

Nice to have:

12. **Network overlay** on a hotkey: ping, packet loss, messages per second, puppets and mirrored fleets.
13. **Friends' abilities on their puppets:** emergency burn, sensor burst, go dark, transponder.
14. **Friendly sparring** between players, with the joint battle on opposite sides (large).

## 84. Colony crisis outcomes kept over a rejoin, and an attack's strength in the log (`Crises`), after 0.2.8

Reported: Fable's colony (Uruk) beat the Sindrian Diktat's attack, but the crisis didn't end, and after a later join the Diktat attacked again.
- **The game remembers a settled crisis in the player's memory:** `$defeatedDiktatAttack` (the Diktat never attacks again once set), the Diktat deal, the Hegemony's inspections, the Luddic Church expedition and deal, the Pather expedition, the large pirate raid, Tri-Tachyon's mercenaries, the League blockade. A fresh copy has the host's player memory, so a friend lost all of these on every rejoin, and got the host's instead.
- **Now:** these are carried in the character file next to the meter (`crisis.flags`) and put back on a fresh copy (same world only), with the Diktat's fuel export bonus. The host's are taken out of a friend's copy first. Calling off the host's crisis operations on a friend's copy no longer counts as the friend beating them (their listener is detached first): before, that gave the friend the host's wins and rewards.
- **Not yet known: why the attack wasn't beaten in that session.** On Fable's game it finished its raid and turned home, so its fleets there never lost two thirds of their strength (the game calls an attack off below 33% of the points it set out with; a fleet below 33% of its own drops out). The fight ran on Fable's or green's game. Now each crisis status line ends with "N% of its strength left (beaten below 33%)", and the owner's log says "our colony crisis: ...: N% left" whenever another player's battle with one of its fleets is written back. The next attack's logs will show where the losses went.
- Logged: "our colony crisis outcomes are back: {...}" on a fresh copy; "the host's N crisis outcomes (attacks beaten, deals made)" in the list of the host's things taken out.

## 85. Paused time: the crisis meter waits, and a lone player's system waits with them (`EconomyCatchUp`, `RouteCatchUp`), after 0.2.8_1

- **The colony crisis meter grew during a player's paused time.** It gains a share of its monthly progress on every economy tick, and the ticks skipped while a player was in a battle, a menu or docked are replayed when they're back (section 65), so the meter climbed for time the player wasn't playing, and crises came faster than in single player. Now, while those replayed ticks run, the meter's maximum is held at its current value (`setMaxProgress`): it can't climb or set off a stage, it can still fall. Logged: "colony crisis meter held at N for the K tick(s) of paused time". The month's last tick, which comes on a normal frame, isn't held (a tenth of a month at most).
- **A star system waits while every player in it is fighting.** Routes caught up on the skipped days (section 82) included the ones in the player's own system or on their way into it: a player taking on an attack (the Diktat's bombers, say) one fleet at a time came back from each battle to find the next fleets had arrived, or finished, meanwhile. One rule now: when the date's jump is our own battle time (the battle and its dialogs, until we're back on the map) and every other player in our star system is in a battle too (going by the players' own status reports), routes in that system, travelling into it, or waiting to leave from it, are left as they were, with their delay. A player alone there is the same rule with nobody else to ask. Menus and docking don't hold it, ours or anyone's: only battles. The rest of the sector still catches up. Hyperspace isn't held. Logged at the end of the catch-up line: "N in or bound for X waited with us (everyone there was fighting)".
- **For the route record (0.2.9):** a system whose players are all fighting is held at that player's time; the record has to accept that player's game reporting those routes behind the shared date, rather than moving them on.

## 86. Friends' logs go to the host (`LogShare`, `shareLogWithHost`), after 0.2.8_3

So bugs on a friend's game can be found without asking them for their starsector.log.

- **Captured on every game:** every MultiSector line, and warnings and errors from anything (the game, other mods), with the first 15 lines of a stack trace. A log4j appender on the root logger, added first thing in `onApplicationLoad`.
- **Friend:** sent to the host every 5 s while connected, up to 300 lines or 60 KB a message. Told once per connection in chat; off with `shareLogWithHost: false`.
- **Not sent yet** (offline, in menus before joining, a crash): kept on their PC in `saves/common/multisector_mylog.data`, written every minute, after each send, and at once on an error (the game may be going down). Sent first on the next connection, between "==== not sent from an earlier session on this PC" lines. Up to 3000 lines kept, 6000 queued.
- **Host:** writes each friend's lines to `saves/common/multisector_log_<player>.data` every 30 s and when the session ends, with a "<player> connected" line each session, kept to the last ~2 MB. The host's own lines aren't queued (it has its own starsector.log).
- **Limit:** a crash before the last error line was written loses only lines from the last minute that weren't errors.

**Not tested in a game yet.**
