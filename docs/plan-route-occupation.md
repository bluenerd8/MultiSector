# Plan: a world that keeps breathing (the world in combat, routes, battles nobody shared)

Worked out on 9 Dec on a PC without Starsector, then checked and extended on the main machine on 8–10 Dec (next section). Built so far: route catch-up on date jumps (0.2.8, not released).
Part of design section 77 ("One set of fleets for everyone").

## What this should fix, and what it doesn't

**Fixes (or largely fixes): everything caused by each game running its own fleets, at its own pace.**

| Issue | Fixed by |
|---|---|
| Frozen systems while the driver is busy (section 77, problem 1) | route plans run everywhere (engine, step 0); fleets around players need stage 2 or the system borrow |
| A lone player's battle shows them fighting nothing | route occupation (steps 1–4) |
| Extra fleets and stand-ins, each game rolling its own routes (section 77, problem 2) | same seeds from the host's ledger (step 5) |
| Armadas at pirate bases and other route fleets (checklist: "not fixed yet") | per-route state ledger: losses carried over |
| Fleets respawning at full strength | per-route state ledger |
| Routes drifting after battles and menus | schedules on the shared date (step 0) |
| Less to do with more players in one area | the bucket |
| Partly: Nexerelin war-fleet leftovers (stand-ins after a friend, claiming a fleet in a battle) | Nexerelin routes run the same way everywhere |

**Not touched:**
- colony data over joins (stockpiles, crisis meter, comm directory, storage, colour);
- characters and saves;
- battle view visuals (Aizawa missiles);
- salvaged objects coming back (`WorldObjects`);
- story-quest fleets and mission targets (one-off fleets, not routes);
- income proration.

**Cautions:**
- Replacing the route manager touches every fleet in the game. Stage it behind config flags, and keep the old behaviour switchable until a few sessions confirm it.
- Most of the fixes need step 0 (the engine) and step 5 (the host's ledger). Route occupation alone only fixes the battle view.

## Agreed 8–10 Dec on the main machine (where this differs from below, this wins)

### Checked against the game's source (`starfarer.api.zip`)
- **Routes move by time advanced, not by the date.** `RouteManager.advance(amount)` turns the frame's time into days and `advanceRoutes(days)` adds them to the current segment. So every date jump (battle, menu, docked) left that game's routes behind. Fixed in 0.2.8 by `RouteCatchUp` (below).
- **A route with a real fleet doesn't move its segments itself;** the fleet's AI does (`goToAtLeastNext`). So a real fleet that chases or fights goes off its timetable, and whoever runs it must write back position and progress.
- **The manager makes a route's fleet real itself** (`activeFleet = spawner.spawnFleet(route)`); `RouteData.setActiveFleet` isn't public. A planned route's fleet can't be spawned by hand from outside: it needs our own manager, or Nexerelin's `setForceSpawn`.
- **`setDelay` holds a route as a plan.** Friends already hold Nexerelin's operations that way (`NexBridge`).
- **Most managers count their routes by source** (`getNumRoutesFor`), so routes made elsewhere and added to the host's list count toward the host's limits.
- **Route spawners seen in every census so far** (all four of the user's logs, with Nexerelin, Underworld, JYD, Industrial Evolution, Starlords and others): only vanilla's: `MilitaryBase`, `LionsGuardHQ`, `EconomyFleetRouteManager`, `MercFleetManagerV2`, `MiscFleetRouteManager`, `RuinsFleetRouteManager`, `RaidIntel`, `LuddicPathCellsIntel`, `NearbyEventsEvent`. Mods' factions plug into these (JYD convoys are vanilla trade routes). Underworld's Cabal and the roaming pirates and Pathers are disposable managers, not routes: the bucket's, not the ledger's.
- **Size, from the census:** about 310 routes in the sector, about 30 of them real at a time, about 100 new ones every 5 minutes.

### What happens today while the host fights (traced in the code)
- **Keeps going:** the shared clock and the network thread (relaying positions, chat, salvage locks: `ObjectLockTable`), and each friend's own world (their routes, their colonies, their economy copy). That's why host battles feel seamless now: friends run local simulations.
- **Waits for the host's campaign:** market stock answers and friends' trades (`MarketSync.hostFrame`, queued; two players could buy the same item meanwhile), fleets in the areas the host drives, Nexerelin, bases, bounties, war fleets near friends (stand-ins gone after 3 s), and the host's own routes (now caught up by `RouteCatchUp`).
- Once the host's ledger holds friends' route managers, a host battle would pause new departures for everyone. The deputy (below) covers that.

### Design decisions
1. **The host owns the routes; whoever meets a route first makes it real, records its makeup, and reports back.** Friends never create world routes. The first game to make a route's fleet real sends its makeup (ships, officers) to the host; anyone who meets that route later builds exactly that fleet. Same seed alone isn't enough: spawners also read market size, stability and doctrine, and some code rolls its own randomness.
2. **One rule for who runs a real fleet: the nearest player's game (agreed 10 Dec; replaces the per-area driver for route fleets, and the case list for option B).** For each real NPC fleet, the nearest *active* player is "the player": the fleet runs on their game, with the game's own AI against a real player fleet, so everything player-specific works there unchanged (scans, tribute, transponder checks, pursue flags, encounters, mods' own; the base game's public source alone calls `getPlayerFleet()` 766 times in 303 files, so nothing central could cover it). Every other player is an ordinary fleet to that AI: the NPC presence of option A (their faction, their standings, their real signature). Everyone who doesn't run a fleet follows it.
   - **Load:** what a client runs today and in single-player (the real fleets within 1.6 ly of its player, typically 10–40). New: taking makeup from the host instead of rolling it, and sending positions of the fleets it runs to nearby players.
   - **Two or more players near each other:** each fleet goes to whoever is nearer. It switches only when the other is clearly nearer (a margin, e.g. 30% or 1,000 units), never in a battle, dialog or encounter. A patrol heading for B to scan them becomes nearer B as it comes, so B's game takes it, and the scan happens on B's game with vanilla code.
   - **A fleet A runs that goes for B:** stopped before the fight starts, and the encounter opens on B's game (as `FleetLocks` does on engaging today).
   - **The hand-over:** with the route record every game has the same fleet (same id and ships), so it's "you run it now" with orders, position, losses and memory flags. The host records the runner.
   - **To watch:** players flying together cause the most hand-overs; the margin and "never mid-encounter" should keep it down. Log them.
   - **Not route fleets** (guarded places, story and mission fleets, fleets aimed at one player, player-local spawns until the bucket): today's per-area driver and publish-and-follow, until moved to the same rule.
   - **Only active players run fleets.** A player in a battle, a menu, docked or paused stops running them; each fleet they ran (except those in their own battle) goes to the next nearest active player, who already has the same fleet and carries on. Back on the map, fleets near them return by the rule. This replaces section 77's system-level "borrow and hand back": nobody drives a system, so nothing is borrowed. With no other player near, those fleets stand still, as in single-player, unseen.
   - **No solo-player exception.** A player alone in a system follows the same rule: they run the real fleets near them, but what exists (routes, makeup) is always the host's, and their game only reports losses, position and progress back. One code path; a second player arriving just becomes nearer to some fleets.
3. **Our own route manager, built small.** Step 0 first without replacing the manager (catch-up by `advanceRoutes`, holding by `setDelay`, new routes noticed by walking the list as `RouteCensus` does). Our manager comes in only to hold the *settling* calls on friends (route ends, delay checks, abstract fights), so a route's outcome is decided once, by the host. It treats routes by spawner type: classified ones get our rules, unknown ones pass through untouched. With Nexerelin it must extend `NexRouteManager` (Nexerelin and `NexBridge` cast to it), so two builds.
4. **The deputy ("route host") during host battles.** After about 20 s of the host in battle, the host's network thread names the first friend on the map. That friend releases its held route-making managers; its new routes go to the host's network thread, which stores and relays them. On the host's return the deputy holds them again and the host adds what was made (its managers count them by source). If the deputy leaves or fights, the next friend takes over; with nobody on the map, nothing is made. The deputy's managers have stale timers: harmless, the counts keep the world full. **The whole host can't move** (economy, markets, Nexerelin's decisions, story, crises run there; only a full save could carry them), so those still wait. **The deputy is the design, not a fallback:** it uses the game's own planners on a running campaign, so there's no planner of our own to write and nothing to run from combat. Every game still moves route *plans* on the shared date (and the host catches up after its battle); only new departures need the deputy. It plans from the host's world as friends already have it (markets, owners, relations; the economy estimated locally), and only for self-refilling managers (patrols, trade, salvage, mercenaries). Event-driven routes (raids, Pather cells, nearby events), Nexerelin's operations, and any manager with private state of its own stay host-only and wait.
5. **Encounter records live on the host's network thread,** not in sector memory, so they keep working while the host fights; written into the save when it's back on the map.
6. **A background ("dedicated") host is optional, later:** a launcher option "host without playing". It fixes host-only decisions pausing, but not drift, stand-ins or friends' areas freezing. The route engine is needed regardless.
7. **The story: the host holds its state, the player who takes a quest plays it (agreed 10 Dec).** A quest is the game's own code (dialogs, stage scripts, its fleets, "the player"), so it can only run on the taker's game, as in single-player. What moves to the host is the record, the same pattern as routes:
   - **Progress:** players report the story flags they set (section 66's prefixes); the host accepts, records and sends them out. One record, instead of every game relaying to every other.
   - **Who runs a quest:** accepting a big story quest asks the host; it notes the runner ("green is running At the Gates"). Others see progress but can't start it. Fixes two players running the same quest.
   - **Stage actions** (fleets spawned, stage rewards) run only on the runner's game; everyone else only takes the flags. Fixes them happening more than once (section 66's known limit).
   - **Finishing and the world's outcome:** as now (`WorldStory`, host's markers, first finish wins, rewards claimable).
   - **Quest fleets** are the runner's own fleets (the "fleets aimed at one player" exception of decision 2), published as mission targets are. They aren't routes (no quest calls `addRoute`; they spawn by triggers) and stay real once spawned, however far the runner goes, until the quest ends and the runner has been over 3 ly away for 30 days (`MissionFleetAutoDespawn`). So the runner must publish them **wherever they are**, not only in the system the runner is in and owns (today's `MissionTargets` gap), and the runner's game must not hide them where someone else owns the system.
   - **A runner who leaves mid-quest (decided 10 Dec):** their quest fleets' copies are removed from every game at once (only the runner could touch them), and the host frees the questline straight away. The shared progress flags stay, so the next runner starts it from the game's start and stages already flagged may be skipped (best effort, per quest). This matches what happens anyway: a friend's quests aren't kept over a rejoin (missions aren't in `WorldBound` or the character file), so their quest and its fleets are gone when they come back. If quests are ever carried over a rejoin, revisit (hold the questline for them a while instead).
   - **Not shared:** small quests (bar events, contacts' missions) stay each player's own.
   - Independent of the route work; small.

### Limits, and how we get around them
| Limit | Why | Around it | Left |
|---|---|---|---|
| A game in battle runs no campaign code | the engine stops the campaign | clock and network thread keep going; route plans moved from combat; catch-up on return | host decisions wait; the fighting driver's area stands still without a borrow |
| Fleets exist only near a player | each game spawns only within 1.6 ly of its own player | whoever is near makes it real and reports back | away from all players, only plans (as in single-player) |
| Same seed ≠ same fleet | spawners read market state; mods roll their own randomness | first-meeting makeup record | fleets with custom scripts or mod data stay with their game; others follow |
| Plans get settled (raids arrive, routes end) | callbacks run on every game | only the owner (host) settles; others hold the calls | needs our manager, and a decision per manager class |
| AI knows one "player" | scans, tribute, transponder checks, pursue flags read the local player (766 calls in the public source alone) | the nearest player's game runs each fleet; others are option A presence | the puppet-engagement edge; hand-overs when players fly together |
| Time counted by advance, not date | routes, economy ticks, maybe colony growth | catch-up on jumps (economy done, routes 0.2.8, colonies to decide) | anything not found yet: log caught-up days |
| One game runs each fleet | two copies drift | the host records who runs it; first to reach the host wins | a moment of two copies after a race |
| Not all state can be handed over | flags, orders, attached scripts | carry orders, losses, position, known flags | scripted fleets can only be followed |
| Drift is permanent until a rejoin | nothing corrects it today | route list summary now and then; add missing, drop extras, log both | fixed within the check interval |
| The host is the single point | it saves, decides, records | confirmed records; records under game classes; optional dedicated host | the host leaving ends the session |
| Mods | own managers, data, spawns | census, config allow lists, unknown = local as today | each new mod needs one census pass |
| Performance | more real fleets, more traffic | the bucket's per-area cap; updates only to players in the area | measure with 4 players |

**Traffic is not the constraint.** Estimates: new routes ~0.1 KB/s, makeup records ~0.1 KB/s, write-backs ~0.6 KB/s, drift summary ~0.1 KB/s: about 1 KB/s in all, against ~12 KB/s per follower that NPC positions already cost. More real fleets near more players is what costs traffic, which the bucket caps.

**Cost per mod:** none for mods that use vanilla's managers (most factions); ~100–200 lines for a mod with its own route-making manager and spawner; ~300–600 for one that replaces the route manager (only Nexerelin known). XStream (`xstream-1.4.10.jar`, shipped with the game) could turn any route's custom data into text generically, but it would drag the markets and planets it points at along; per-type translators are safer.

### AI: option A in detail (agreed 10 Dec)
- **Each client's fleet is an ordinary friendly fleet to the AI, with that client's own standings:** their colour faction is friendly to all players and has, toward NPC factions, exactly that player's relations (resent on change). The game's AI then chases, avoids and counts allies by its own rules, mods included. Believed (the AI is obfuscated; to confirm in a test): the AI weighs the whole battle that would happen, nearby fleets that would join included. Our hand-made `PlayerAggro` compares one NPC with one client only (≥ 60% of its fleet points, line 273) and ignores allies on both sides.
- **The real signature, not the display one.** Puppets carry +1,000,000 sensor profile and detected range so players always see each other (`PuppetManager`, lines 276–284). Un-hidden from the AI, every hostile in the system would come at once. For the AI the puppet must carry its player's real profile (`PlayerAggro` already sends it); seeing other players has to come another way (forced visible to the local player only: to find in the API). A config multiplier (say ×1.25) only if more aggression is wanted on purpose.
- **Transponder:** every fleet has one in the API; set the puppet's to match its player's, and hostility for flying dark may simply work. To verify.
- **The game weighs a puppet but never steers it,** and never pulls it into a battle by itself.
- **Battle rules (no compounding).** In single-player the campaign stops during a battle, so nothing joins mid-fight; in multiplayer the world keeps moving, so we impose it:
  1. A client in a battle is hidden from the AI again (ignored by other fleets) while it runs; pursuers give up.
  2. A battle's fleets are fixed at its start, on every game (extends `NpcSync.advanceOutsideOurBattle`, which does this for our own battle, to the battles of others our game shows).
  3. Other players can still join, by choice.
  4. A short safe period after the battle (start at about one game day, ~10 s; config), then the option A rules return.
  5. NPCs in someone else's battle are out of play for chasing, avoiding and joining until it ends.
- **Option B is the nearest-player rule (decision 2):** the player-only cases (cargo scans, transponder hostility, tribute demands, pursue-player flags, mods' own) happen because a fleet close to a player runs on that player's game. No list of cases. Option A covers how fleets see players from a distance; the rule covers everything up close.
- Do A with the rule, before the bucket: together they replace `PlayerAggro`'s hand-made chasing with the game's own.
- **Retiring `PlayerAggro` in steps:** its reporting half (standing, sensor profile, transponder, line 111) stays and becomes option A's data. Its chasing is switched off for route fleets in 0.2.10 (config switch to bring it back), and deleted once a test shows the game's AI chasing and avoiding clients properly and non-route fleets have moved to the rule.

### Also to do
- **Market trades during host battles:** answer stock requests and apply trades from the network thread, or lock an item a friend bought until the host has applied it.
- **The hyperspace follow radius as settings** (`ZonePlanner.JOIN` 4,000 / `LEAVE` 5,500) and `NpcSync.PUB_RADIUS` (8,000). Leave the game's route spawn radius alone (shared with every mod).
- **Decisions still open:** colony growth on the shared date (catch up, or pause with the player); Nexerelin-only first, or both builds.

### Build order (agreed 10 Dec, replaces "Build order" below)
1. **0.2.8:** routes catch up on date jumps (`RouteCatchUp`, built: config `routesCatchUp`, on); the progress-ledger rework (built: the join check reads only what the host already gets, design section 81).
2. **0.2.9a:** the host's route record for vanilla types: same routes and seeds everywhere, friends' route-making managers held, the first-meeting makeup record, the drift check. Test session.
3. **0.2.9b:** the deputy. Test session with real host battles.
4. **0.2.10:** losses and checkpoints written back to routes, route occupation (battles nobody shared), then the nearest-player rule with AI option A and the battle rules.
5. **Host-held story (decision 7):** after 0.2.9, any version; it doesn't depend on the route work.
6. **Later:** Nexerelin's manager, the bucket, non-route fleets moved to the nearest-player rule, the dedicated-host launcher option.

Rough size: parts 2–3 about 2,000–3,000 lines in all, most of it the per-spawner translators and the holding of each manager (each needs its source read).

## AI around players who aren't driving (aggro, evasion, cargo scans)

**This plan doesn't move fleet AI to the host.** AI always runs on the game where the fleet is real: the area's driver. The route engine and the ledger change which fleets exist and where their schedules are, not who runs their behaviour.

- **A player alone in an area** drives it. Aggro, evasion, cargo scans and transponder checks are all vanilla on their own game. This plan doesn't change that.
- **A player in an area someone else drives** is a puppet on the driver's game, and the game's AI ignores puppets on purpose, so nothing fights a stand-in. Vanilla behaviour toward them exists only where `PlayerAggro` rebuilds it:

| Toward a non-driving player | Today |
|---|---|
| Hostile fleets chase them | Rebuilt (`PlayerAggro`): their standing, sensor profile, transponder (incl. hostile while it's off), strength check, giving up; caught → encounter on their game |
| Weaker fleets evade them | **Missing** |
| Patrols approach to scan cargo or check the transponder (not hostile) | **Missing** |
| Other non-hostile approaches (pirate tribute demands, etc.) | **Missing** |

**Effect of this plan:**
- Shared route ids mean fewer stand-ins and more real steered copies, so the fleet that catches a player is the real one, with its memory flags.
- The bucket adds fleets in shared areas, run by the driver's game, so the missing rows show up more often. Close them alongside.

**Principle (agreed 9 Dec): no AI of our own. Orchestrate which game runs each fleet, and let the game's AI do the rest.** Every behaviour we rebuild by hand (as `PlayerAggro` does for chasing) misses mods' AI changes. The only reason AI comes into it at all: the game's AI treats only the local player fleet as "the player". Cargo scans, tribute demands and hostility while the transponder is off are written only for it. So each fleet's AI must run on the game where the player it cares about is the real one.

**A. Other players are ordinary fleets of their own faction, to the AI (first, small).**
- A puppet already has its player's colour faction. Give that faction the player's standings, and stop hiding puppets from the AI.
- The game's own NPC-to-NPC logic then chases or avoids them by relations and strength, mods' changes included.
- Orchestrated: when an NPC touches a puppet, the battle is stopped before anything is settled, and the encounter opens on that player's game (as `PlayerAggro`'s "caught" does).
- **Limit:** behaviour written only for the real player (scans, tribute, transponder checks) still doesn't happen to players who aren't driving.
- **Check:** which flag keeps puppets out of the AI now; how the colour faction's relations can follow the player's standing; that the battle is stopped before any autoresolve.

**B. A fleet is run by the game of the player it's dealing with (the goal: fully vanilla).**
- Authority goes per fleet, not per area. A fleet that comes near a non-driving player is handed to that player's game, where its AI runs against a real player fleet. Everything is vanilla there: scans, tribute, every mod's player-specific rules. Everyone else follows that fleet, as followers do now.
- **It extends what exists:** `FleetLocks` already hands a fleet to a player's game when they engage it. B moves that hand-off earlier, to when the fleet comes near. It's also route occupation: the player near a route's fleet occupies it.
- **Cost:** the hand-off carries the fleet's orders and memory flags, the same state as section 77's borrow but per fleet. Two players near one fleet: the nearest wins, with a margin so it doesn't flip back and forth.
- Once B works, `PlayerAggro`'s hand-written chasing can be retired.

**Combined (agreed 9 Dec): A everywhere, B only for the exceptions.** The game already treats an NPC meeting any fleet much as it treats the player (from memory; verify):
- **The same for any fleet (A covers it):** chase or avoid by hostility and strength; detection by sensor profile and range, transponder, going dark and burns; intercepting and engaging. For this, the puppet carries its player's real ships (it does), sensor profile and transponder (`PlayerAggro` already reports these), and a faction whose relations follow the player's standing.
- **Only for the real player (the exceptions):**
  - patrols approaching to scan cargo, and hostility while the transponder is off;
  - pirates and others approaching to demand tribute or to hail;
  - script flags aimed at the player ("pursue player" on vengeance and bounty fleets, "avoid player"), and mods' scripts that read `getPlayerFleet()`.

  What happens *inside* those encounters (the scan, the talk, reputation) already runs on the player's game, since the encounter is handed there. Only the decision to *approach* is missing.
- **So B (hand the fleet to that player's game) happens only when a fleet near a non-driving player could have one of those exceptions with them:**
  - a patrol of a faction whose laws they're breaking (illegal cargo, transponder off);
  - a pirate fleet;
  - a fleet flagged to pursue that player.

  Everything else stays with the area's driver. Hand-offs stay rare, and so does their state-transfer cost.

**Who runs the AI.** The game where a fleet is real runs its vanilla AI. Nobody runs AI on someone else's behalf, and the host doesn't lend its simulation to clients.

| Fleet | AI runs on | Others |
|---|---|---|
| NPC fleets in an area | the area's driver (first there, or a priority claim), whose AI sees other players as real fleets (A) | follow its positions |
| A player's own fleet | that player (their hands) | a puppet: no AI of its own, but visible to the NPC AI as a real fleet of its size |
| A fleet handed over for an exception (B) | the player it's dealing with, while it lasts | follow it, the driver included |
| World-level decisions (Nexerelin, bases, bounties, route ledger) | the host | take the host's results |

The host runs AI only for the area it's in. The open case is still a driver stuck in battle: their area's AI stops with them (stage 2, or the borrow).

**Test (two players, B following A's world in A's system):**
- Hostiles chase B.
- A weak fleet runs from B's strong fleet.
- A patrol comes to scan B with contraband aboard, and with B's transponder off.
- A pirate demands tribute from B.
- Each encounter opens on B's game, and A's game logs the hand-off.

## Top priority: the world must keep running while its driver fights

**The obstacle.** Starsector runs no campaign code during combat. When the host fights, everything that runs only on the host's game stops for everyone:
- Nexerelin: invasions, diplomacy, expeditions, strategic AI (`NexSync`);
- pirate and Pather bases and their bounties (`BaseSync`, `hostOnlyEventManagers`);
- person and system bounties, faction relations (`WorldState`, `HostBounties`);
- Nexerelin war fleets near friends (`WarFleets`, which the host's game spawns);
- NPC markets (`NexMarkets`, `MarketSync`), and story-quest tracking (`StoryQuests`);
- the host's own routes, and every NPC fleet in the place the host drives.

The shared date keeps going as long as any friend is on the map (`holdWhileEveryoneBusy` holds the clock only when nobody is). The friends' games keep running their own surroundings, each on its own driver, but the world as a whole has stopped. When the host comes back the date jumps, and anything that counts time by what it's advanced misses those days.

The same happens on a smaller scale whenever any player who drives a system fights: their followers see it freeze.

**Plan: run the world from combat** (prototype on the main machine, in stages, each behind a config flag):

1. **World scripts with no fleets on the map**, from a combat plugin on the game that's fighting (`JointCombatHook` already installs one there). Run `RouteManager`'s route plans, with spawns and despawns held until combat ends. Then, on the host, run the host-only managers: Nexerelin's, the `BaseEventManager`s, and bounties.
   - **Time source:** take the step from the shared clock (`SharedClock.now`, or the received clock on a friend), not from combat's own time. Then combat speed-up, combat pause and fast-forward elsewhere all come out right, and nothing is counted twice when the date jumps after the battle.
   - **Precedent:** `NpcSync.answerLocksInCombat` already changes campaign state from combat.
2. **Fleets in the driver's place, and publishing them:** `keepWorldMoving` (`fleet.advance` in 0.1 s steps), run from combat. Bring its guards along:
   - the player's fleet stays flagged as ignored by other fleets;
   - a fleet that joins our battle is taken back out (`advanceOutsideOurBattle`);
   - add one more: no encounter may start with any player fleet or puppet during the battle.

   This is the part section 77 set aside as a crash risk: an NPC engaging someone mid-battle.
3. **Fallback where stage 2 isn't safe: borrow and hand back** (section 77, item 6). Another player's game runs the system while the driver fights. With route ids shared, the follower already has the same fleets.

### Alternatives considered: handing the world to a temporary host

**World handover (a client runs the world while the host fights): kept as a last resort.**
- It needs the host's *current* state of everything it alone runs: Nexerelin's diplomacy and strategic AI with every operation mid-way, bases, bounties, markets. Friends' copies hold those managers stale on purpose (`BaseSync`, `NexBridge`). That's close to sending a save at the start of every host battle.
- Handing back is a merge of everything the temporary host decided into the host's world, and a failed merge forks the world. This repeats for every battle.
- With the route engine, what keeps the world *moving* (fleets on routes, operations travelling, schedules) already runs on every game from the shared date. What's left on the host alone is *decisions*: new invasion targets, diplomacy events, new bases. Waiting a few real minutes for those is barely noticeable. So a handover mostly buys earlier decisions, at a world-sized transfer and merge each time.

**Dedicated host (cheap, no new code for the world part): worth offering.**
- The host is a second copy of the game that stays on the map and never fights, docks or opens menus. It can run on the host's PC (about 2 GB per copy with the current `vmparams`) or a spare PC. The real person joins it as a friend.
- Everything only the host runs never freezes.
- **Catch:** the save's player character is the host's. An existing save needs its host character moved to the friend side. New campaigns can start with a placeholder host character.
- Friends' battles still freeze the systems they drive: the system-scale borrow (section 77, item 6), or running fleets from combat, is still needed for those.
- To make it practical later: a launcher option "host without playing", which parks the placeholder somewhere quiet, never claims a system as driver, and skips its own spawns.

### Our own route engine (how to do stage 1 and the route timing)

Replace the game's `RouteManager` with our own subclass, adapted from the vanilla source.

- **The source:** `RouteManager` is in the API's `impl` package, shipped as source in `starsector-core/starfarer.api.zip`. Read it first and copy only the parts we change.
- **Installing it:** `RouteManager.getInstance()` reads the manager from sector memory, so ours, placed there, runs every route: vanilla's, Nexerelin's and other mods'. Each route's spawner (`RouteFleetSpawner`) still belongs to whoever made the route, so fleets are still built by their own code.
- **What it changes:**
  1. Schedules follow the **shared date**, not time advanced. Every game has every route at the same point, whatever its player is doing.
  2. **Plans and fleets are split.** Moving plans is pure data and runs from the combat plugin too. Spawning and despawning run only on the campaign map, and those due during a battle run right after it.
  3. **One entry point for new routes,** the hook for the host's ledger (0.2.4a) and the per-route state (losses, orders).
- **Catches:**
  - **Nexerelin replaces the manager too** (`NexRouteManager`; `NexBridge` checks for it). Build two versions, one extending each, and use the Nexerelin one only when it's present. If another mod's manager is installed, leave it alone and log it.
  - **Saves:** the manager is saved with the game. Put the original class back before every save (`releaseForSave`) and ours back after, so a save never needs MultiSector to load. Carry the routes across both ways.
  - **Same rules as vanilla otherwise:** spawn and despawn distances, the days unseen before a fleet goes back to a plan, and what spawners are told. Any difference changes every mod's fleets.
- **Whoever makes a route's fleet real runs it, and writes back to the host's record (agreed 9 Dec).** Far from the host this is clean: the host only has the route as a plan, so nothing competes. Precedents: `WarFleets` (friends' losses go up to the host's Nexerelin operation), `NexMarkets` (friends' raids go up), `FleetLocks` results.
  - **One game runs a route's fleet at a time.** The game that makes it real takes the route (recorded by the host). That's normally the area's driver: occupying a route. Any other game that would make it real follows that fleet instead. If the running game disconnects, the host keeps its last record and the route goes back to being a plan.
  - **What's written back:**
    - events: ships lost, the fleet destroyed;
    - checkpoints now and then: position, orders, where it is in its schedule. A fleet that chased or fought can be off its timetable;
    - a final record when it goes back to being a plan;
    - flags that matter later ("recently defeated" and the like).
  - **Each write overrides the host's record,** which is the truth for that route. Whichever game makes it real next starts from it, so a fleet beaten far from the host doesn't come back at full strength near the host. This is the per-route state ledger, fed by whoever ran the route.
  - **Plans stay identical.** Between real stretches, the route runs on the shared date on every game. The final record only moves its starting point.
  - **Still the host's:** settling world routes (an invasion arriving as a plan, a route ending). A client reports what happened to the fleet; the host's managers decide what it means.
  - **Verify:** what vanilla does when a fleet goes back to being a plan (probably the route takes the fleet's position). If so, the final write-back hooks that one step.
- **Plans can't touch players, but they can change the world.** A route that's only a plan has no entity, sensor contact or AI, so it can't be hailed, chased or fought, and NPC-vs-NPC fights only happen between real fleets. That's why plans can run on every game, and during combat, safely. But a plan still reaches the end of its schedule, and its owner acts on it: a vanilla raid or Nexerelin invasion arriving as a plan is settled abstractly by comparing strengths, and a route ending calls back to its spawner or intel. If every game settled those, each could roll a different outcome (an invasion succeeding on one game and failing on another).
  **So:** moving plans runs everywhere. Settling them (abstract fights, route ends, spawner and intel callbacks) runs only on the route's owner, which is the host for world routes. The other games hold those callbacks and take the owner's result, as friends already take the host's Nexerelin news. **Verify in the source:** where vanilla (`RouteManager`, raid and fleet-group intel action stages) and Nexerelin resolve an abstract route, so the engine can hold exactly those calls.
- **Nexerelin first (agreed direction, 9 Dec):** with Nexerelin, extend `NexRouteManager` instead. Its routes (`NexRouteData`) already expose public hooks that `NexBridge` uses and that work in play:
  - `setForceSpawn(true)` makes a route's fleet real on the next pass. This answers "spawn a planned route's fleet" for occupying a route; `WarFleets` already relies on it.
  - `setDaysSinceSeenByPlayer(0)` keeps a fleet from going back to a plan, for holding an occupied route.
  - `getFleetToRoute()` finds a fleet's route directly.

  To verify in Nexerelin's source (public on GitHub): does Nexerelin's manager make *every* route a `NexRouteData`, vanilla patrols and traders included, or only its own? `NexBridge`'s warning ("the route manager isn't Nexerelin's ... until this save is loaded again") suggests all of them. Schedule timing is probably still vanilla's (inherited from `RouteManager`), so our subclass still overrides that part.

  **Decision to make:** the README says Nexerelin is optional. Either build the Nexerelin version first, with vanilla games keeping today's behaviour until a vanilla version exists, or make the breathing-world features require Nexerelin.
- **The bucket goes through it (section 77, item 3).** Today only the driver's world counts in a shared area. Other players' games roll their own spawns and then hide them (`NpcSync` follower extras, `SourceFleets.trimHidden`), so more players in one place means less to do for each. Through our engine:
  - Every route passes through the engine, which holds a player-local route's spawn (roaming pirates and Pathers, scavengers, mods' spawns around a player) and proposes it to the host when it comes near a player (see "When a suggestion fires"), instead of making a fleet that's then hidden.
  - The host admits proposals against the area's budget: a star system, or a cell about 2 ly across in hyperspace. One player gets the vanilla amount, and each extra player adds about +50%. The numbers are config and logged.
  - An admitted route goes to every game with its source and seed: the same fleet id everywhere (`RouteIds`), a schedule on the shared date, and one shared fleet rather than stand-ins.
  - World routes (patrols, trade, Nexerelin operations) don't go through the bucket. They're the host's ledger, one set regardless of how many players there are.
  - **What clients contribute (proposed 9 Dec; class names from memory, check against the census and the source):**
    - **Yes: fleets that exist because a player is near.** Roaming pirates and Luddic Path fleets (vanilla's disposable fleet managers), mercenaries, scavengers. They're the "things to do" that thin out per player as more players share an area.
    - **Never: world routes.** Market patrols, trade convoys, smugglers, pirate and Pather base patrols, Nexerelin operations. One set, from the host's ledger. Copies would double patrols and break the link between convoys and the economy.
    - **Never: fleets guarding a place.** Remnant stations, derelicts, anything built on `SourceBasedFleetManager`. Their count belongs to the place (`SourceFleets`). Contributions would refill a system the group just cleared.
    - **Never: one-of-a-kind fleets.** Story, missions, bounties.
    - **Never through the bucket: fleets aimed at one player.** Crisis, vengeance, inspections, blockades, punitive expeditions. They're that player's own, published as theirs, never dropped.
    - **Maybe: mods' own spawns.** Off by default, and allowed per manager class in config (`bucketManagers`) once the census shows what each does. Until listed, log "would have suggested <manager>" so they can be decided from sessions.
    - **Verify first:** vanilla's roaming pirates and Pathers probably come from disposable fleet managers that spawn fleets directly, not through `RouteManager` (the census lists them separately). If so, the main kind of fleet to contribute bypasses our route engine and needs its own hook on those managers. This decides how much of the bucket the engine covers.
  - **When a suggestion fires (agreed 9 Dec): on proximity only, never at creation or on a timer.** A route is created as a plan, often far from anyone, and it only matters once its fleet would appear near a player. So a suggestion fires at the moment a contributor's player-local route would turn into a real fleet: its plan comes within the vanilla spawn range (about 1.6 ly) of a player, in an area someone else drives. Our engine holds the spawn at that point and asks the host.
    - A player arriving in an area someone else drives: their own player-local routes within spawn range, hidden today, are suggested then, under the same rule.
    - A route that never comes near a player is never suggested. It stays a plan on its own game, as in vanilla.
  - **What can be suggested:**
    - player-local types only (from the census);
    - routes whose fleet would appear in the shared area (the proximity rule above);
    - only from a player who has been there about 2 game days, so not on a flyby.
    - Fleets aimed at one player (revenge, crisis, bounty targets) skip the bucket. They're never dropped, and are published as that player's, like `MissionTargets`.
  - **What the host checks before admitting:**
    - **Budget from the driver's own count:** contributed fleets allowed ≈ the driver's live player-local fleets in the area × 0.5 × (players − 1), averaged over a few days. That follows what vanilla and the mods actually produce there, with no fixed numbers per mod.
    - **Rate limit:** about one admission per area every couple of game days, so an arrival batch trickles in.
    - **Round robin** between contributors.
    - **A cap per manager type** at its share of the budget, so the mix stays as vanilla's.
  - **A rejected suggestion stays a plan** on the proposer's game: the route goes on (it counts toward its manager's numbers), but its fleet isn't spawned. If it were deleted, the manager would see itself short and roll again, sending the same suggestion in a loop. It can be suggested again the next time it comes within range, once that area's rate limit allows, so it isn't asked every frame.
  - **Open:**
    - Which managers are player-local: sort them from the census lines (0.2.4); the friends' logs are still needed.
    - Fleets aimed at one player (revenge, crisis) depend on scripts on that player's game, so they may have to stay theirs and be published, like `MissionTargets`.
    - When a contributor leaves: their routes run out, or the host carries them on.
- **Its limits:** it doesn't simulate fleets, AI or battles away from players. Neither does the game: far from players the world is routes only. Owning the routes means owning the part of the world nobody is looking at, which is the part that freezes now.

**Safety for the prototype:**
- Catch every exception per script, and switch the feature off after repeated errors, as `keepWorldMoving` does.
- Log once per battle: "the world ran N days during our battle: M scripts, K fleets moved, J spawns held for after".
- Find out which scripts reach campaign UI code (messages, intel pop-ups, dialogs) and hold those until combat ends.

**To find out first, with the API:**
- what the sector's own frame advance does, in order (scripts, listeners, `RouteManager`, economy), so stage 1 can call the same pieces;
- whether `RouteManager` can advance schedules without spawning;
- which host-only managers are plain `EveryFrameScript`s that can be called directly.

**Test:**
1. The host fights for about 3 minutes while a friend is on the map, far away.
2. On the friend's game, Nexerelin news, base and bounty timers, and war fleets near them keep going during the host's battle.
3. Afterwards, the host's log shows the days run in combat and no big catch-up.
4. Repeat with a friend driving a system: their followers see the system keep moving.

## Route planning stops whenever a game isn't on the map

What each game runs, by what its player is doing (traced in `ClockSync`, `ClockAccess`, `NpcSync.keepWorldMoving`, `Escort`):

| Player is... | Date | Planets here | Own fleet | NPC fleets here | `RouteManager` and other campaign scripts (spawning, despawning, route progress, fleet managers) |
|---|---|---|---|---|---|
| On the map | runs | orbit | flies | own AI | **run** |
| In a menu or screen (Esc, F8, cargo, refit) | follows the shared clock in small steps (`ClockAccess.follow`) | orbit | flies its course (`Escort`) | moved by hand (`fleet.advance`) if others follow this world | not run by the mod; whether the game runs it here is to verify (the user saw routes progress) |
| Docked at a planet or station | follows (`ClockSync.docked`) | orbit | rides with the planet | moved by hand, as above | as for menus: to verify |
| In a fleet dialog | waits, catches up after | wait | stays put | moved by hand, as above | **stopped** |
| In a battle | waits, then jumps (`ClockAccess.set`, "caught up N days") | jump with it (`advanceOrbits`) | stays put | **frozen** (no campaign code runs in combat) | **stopped** |

So, as far as the code shows:
- **In menus and docked, fleet movement continues.** `fleet.advance` runs each NPC fleet's own AI, route assignments included, so route fleets that are already out keep flying their routes. The user has seen routes progress in menus and docked, which fits. **Not settled:** whether `RouteManager` itself runs there. That covers routes that are still only plans moving on, spawning and despawning, and fleet managers making new fleets. Nothing in the mod runs it or catches it up, and section 14 says "only fleets move: spawning, NPC battles and the economy wait", but that hasn't been checked in a game.
- **In battle, nothing runs.** That's the frozen system the followers see (section 77, problem 1). A campaign day is about 10 s, so a 3-minute battle is about 18 days.
- **Afterwards the date jumps, but the routes don't catch up.** `ClockAccess.set` and `follow` give the skipped time to the economy (`EconomyCatchUp.skipped`) and to the orbits (`advanceOrbits`), and to nothing else. Any script that counts time by the `amount` it's advanced by, rather than by reading the date, never gets those days. Section 69 found exactly this for the economy ticks.

**What to verify first on the main machine (needs the API):** does a route's schedule move on by time advanced (`RouteManager.advance(amount)` adding to each segment's elapsed days), or by the date? If it's by time advanced, every battle and every menu puts that game's routes behind everyone else's, and by a different amount on each game. Then the same route is at a different point of its schedule on each game, and occupying routes (below) and the host's ledger would match the wrong fleets, or fleets in the wrong place.

**Fix options, once that's known:**
1. **Catch the routes up when the date jumps,** the way `EconomyCatchUp` does for the economy. Give `RouteManager` (and the guarded-place managers, `SourceBasedFleetManager`) the skipped days in steps, back on the map, after the jump. This is the smallest change, but it runs spawning logic for days at once: check it doesn't spawn a burst of fleets around the player.
2. **Route progress from the date,** in a `RouteManager` subclass placed in sector memory (`getInstance()` reads it from there; section 77). A route's position is then a function of the shared date and is the same on every game, however long anyone spent in menus or battles. This matches section 77's "with nobody near, the route ticks as a plan, the same on every game, since its schedule is time-based and the date is shared". It's only true once the schedule really reads the date.
3. **During menus, run `RouteManager` by hand** alongside `keepWorldMoving`, so a game in a menu doesn't fall behind at all. It still can't help in battle: no campaign code runs in combat, and section 77 set aside advancing from inside combat as a crash risk. Battles still need option 1 or 2, and borrow and hand back for the followers.

Option 2 is the one the rest of this plan needs. Option 1 is a stopgap that can ship first.

### Colonies: does growth keep to the shared date?

- A colony runs only on its owner's game. `ColonySync` holds other players' colonies as the owner last described them, and keeps construction from progressing on its own there.
- **The user's observation:** colony progression does go on, on the owner's game and the host's. What isn't known yet is whether it keeps up with the shared date through the owner's time in menus, docked and in battles, or only for time on the map.
- If growth (population, immigration) and construction or upgrade progress count the time advanced each frame rather than reading the date, they'd stop while the owner's campaign is stopped.
- The date jump doesn't make up for it. `ClockAccess` gives skipped days only to economy ticks and orbits. `EconomyCatchUp` fires only the tick listeners (the money), and "the economy's own recalculation for that tick is left to the next real one".
- If so, a player who spends a lot of time in battles or markets would see their colonies grow and build more slowly against the shared calendar than in single-player. If the test below shows no difference, drop this section.

**Verify on the main machine:** what drives population growth (`CoreImmigrationPluginImpl.advance`, and who calls it with what), and `BaseIndustry` build and upgrade progress. Test: note a colony's growth and a building's days left, spend about 10 in-game days in a market, then compare with the same 10 days spent on the map.

**Decision needed:** 0.1.58–0.1.60 deliberately count docked, menu and battle time as paused for income and costs (`DockedTime`). Should colony growth and construction:
- (a) catch up with the shared date (the world is consistent), or
- (b) stay paused with the player (consistent with the income rule)?

If (a): catch up the skipped days per colony when the date jumps, the same way as option 1 for routes.

## Battles nobody shared (the bug that started this)

### Reported

A player fighting far from everyone else, in a system or in hyperspace: a friend who flies over to help sees their fleet fighting nothing. No enemy is shown and there are no battle flashes. Joining the battle and the battle view itself work fine.

### Cause (traced in the code)

1. **Nothing was ever published.** `NpcSync.publish` sends NPC fleets only while someone follows our world (`s.hasFollowers(myId)`). A player alone has `pubLoc == ""`, so their fleets have no handles.
2. **The enemy is dropped from the fight message.** `JointBattle.sides()` puts an NPC fleet in only if `NpcSync.ownerHandleOf(f)` is non-null. With no handles it's null, so the enemy side is empty.
3. **Publishing can't start once the leader is fighting.** Campaign scripts stop in combat. The fight message still goes out every 2 s (from the combat plugin), but `NpcSync` doesn't run there.
4. **In hyperspace, the helper may own the group.** `ZonePlanner.planHyperspace` makes whoever has been in hyperspace longest the owner. If that's the helper, the leader's `{owner, handle}` doesn't match a world the helper follows, so `NpcSync.fleetFor` returns null even when there is a handle.
5. **So the battle is never shown.** In `BattleView.update` side two is empty, `firstFree(two)` is null, and it returns before `createBattle`. The leader's puppet sits there alone.

### Fix: occupy the route

The route, not a publisher's handle, is what identifies a fleet on every game. Almost every routine fleet (patrols, traders, pirates, scavengers) comes from a `RouteManager` route. `RouteIds` already gives a route's fleet the id `msr_` + hash(source, seed), so it has the same id on every game.

The fix is a hold keyed by route (source + seed), which every game applies to its own copy of that route:

1. **The leader names the route.** Each NPC fleet in `sides` carries its route key: the route whose `getActiveFleet() == f`, found the way `RouteIds.frame` walks `RouteManager.getInstance().getRoutes()`. Keep `o`/`h` alongside for fleets the watcher already follows.
2. **Every game occupies that route.**
   - **Its fleet is active here:** hold it (`FleetLocks.freeze`-style) and put it in the shown battle (`BattleView`).
   - **The route is only a plan, and our player is there:** spawn its fleet at the battle and hold it.
   - **Our player is elsewhere:** hold the route as a plan, so it can't spawn and roam somewhere else meanwhile.
   - **When the battle ends** (`fightover`, or 7 s without word): release the hold. Also before every save, as `BattleView.releaseAll` does.
3. **Losses go back to the route.** After the battle, the leader sends the ships lost (or "destroyed") by route key, and every game applies them to its own copy, or ends the route. This is the start of section 77's per-route state ledger (item 4). It also stops the fleet coming back at full strength on the helper's game.
4. **Fallback for fleets without a matching route.** This covers non-route fleets, and routes whose seeds differ until the host's ledger exists. The fight message also describes the fleet: id, shared faction (`ColonySync.sharedFaction`), name, variant and hull ids (max `NpcInfo.MAX_SHIPS`), and x/y. The watcher tries, in order:
   - its own fleet with the same id;
   - its own fleet with the same name within about 1,000 units (not hidden, not a puppet, not in another battle);
   - a display-only stand-in. Build it the way `NpcSync.spawnMirror` does: `fill`, `MIRROR_FLAG`, `setDoNotAdvanceAI`, `FLEET_IGNORES_OTHER_FLEETS`, `setNoAutoDespawn`. It's removed when it leaves the shown battle, when the battle ends, when the watcher leaves the location, and before saves.

### Limits

- **Routes need the same seed on both games.** That's true for routes that came with the save copy, but not for routes rolled after it: those differ per game until the host's route ledger (0.2.4a). Until then, step 4 covers them.
- Stations stay out, as now.
- A Nexerelin war fleet or mission target that a watcher shows under another id may appear twice during the battle (fallback only).

### Check against the API first (couldn't be checked here)

- Is `RouteManager.RouteData.setActiveFleet` public?
- Does `route.getSpawner().spawnFleet(route)` add the fleet to its location itself? And what does `RouteManager` do around it (setting the active fleet, the fleet-to-route map, despawn bookkeeping)? A hand-spawned vanilla route fleet must be registered exactly as the manager does it, or it will save half-registered.
- How do you hold a route as a plan? Options: hold its fleet once it spawns, or keep the manager from spawning it (a `RouteManager` subclass placed in sector memory, as section 77 notes; `getInstance()` reads it from there).
- Precedent for Nexerelin routes: `NexBridge` forces a spawn with `NexRouteData.setForceSpawn(true)` and un-forces before every save.

## Build order

0. Read `RouteManager`'s source (`starfarer.api.zip`), then build our own route engine (above): schedules on the shared date, plans run from combat too. Everything below assumes the same route is at the same point on every game.
1. Add the route key to the fight message, and occupy routes whose fleet is already active on the watcher's game. Needs only `getActiveFleet`, `getSource` and `getSeed`, which `RouteIds` already uses.
2. Spawn the fleet from a plan (with Nexerelin: `setForceSpawn`).
3. Send losses back to the route after the battle.
4. Build the stand-in fallback.
5. The host's ledger for world routes, then the bucket for player-local routes, both through our engine (section 77, items 2 and 3).

## Test

1. Two players far apart. A engages a patrol in hyperspace. B flies to A.
   - B sees A's fleet and the patrol drawn together, with battle flashes.
   - B's log names the route it occupied.
2. After the battle, B's copy of the patrol shows A's losses, or is gone if A destroyed it.
3. Repeat in a star system.
4. Repeat in hyperspace with B there longer than A (B owns the group).
5. With a fleet that has no route (or a post-copy route), B sees a stand-in, and it's gone once the battle ends.

## Side note: compiling on a PC without the game

Copy these from the game's `starsector-core` folder into a folder on that PC, then point `STARSECTOR_DIR` (or `tools/dev.ps1`) at it, so `dev build` can compile there:

- `starfarer.api.jar`
- `json.jar`
- `log4j-1.2.9.jar`
- `lwjgl_util.jar`
