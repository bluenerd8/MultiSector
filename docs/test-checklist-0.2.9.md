# MultiSector 0.2.9: test session checklist

Everyone on **0.2.8_4** or newer (hot updates are 0.2.7_1, 0.2.7_2 ...) (check the version in the launcher). After the session, everyone sends their logs the usual way. Note who was host, and roughly when anything odd happened. The log lines below are in `starsector.log`; search for the text in quotes.

Tick what worked, cross what didn't, and add a line about what you saw. Items confirmed in the first session have been taken off the list.

## Results so far (first session, host's log checked)
- No MultiSector warnings or errors in the host's log, and no "Fatal: null".
- Fixed since, to retest in 0.2.5 to 0.2.7 (see **Retest** below): the fleet resuming its course in menus, and no notice for a base destroyed by someone else.
- Still needed: the **friends' logs** (census, crises, "fleets lost at", "hidden fleets removed", bounty notices, Aizawa missiles), and the exact wording of the "not restored" message from Restore character.

## Results 0.2.8 (host log, 10-11 Dec)
- Ticked below: crisis meter kept over a rejoin, comm directory duplicates gone (host side), ledger lines, first join check, fleets lost at Nexus, Fable's crisis chat lines, route catch-up after host battles.
- **Not seen yet:** a real join check (nobody left and rejoined with a record to compare), battle orders (nobody joined the host's battles), factions list and fleet names (friends' games only), anything on a friend's game.
- **Worth knowing:** while the host fought, the shared date ran about 0.22 days a second, twice normal speed. Not friends (they can't fast-forward on this setup): the host's own fast-forward stayed on through its battles. That's kept on purpose (the world doesn't slow for the host's battles).

## Results 0.2.8_4 (12 Dec: host log and both friends' logs)
- Ticked below: join checks, relays coming back to their owner, bounty notices on friends' games, route catch-up in friends' menus, crisis meter held while paused, fleet doctrine kept, paused days by date, friends' logs reaching the host.
- **Found and fixed (next build):** friends' colonies "attacked" out of nothing after host battles; the host's relays read as the friend's own on the friend's game (one was taken); crisis news chat line still breaking on "%"; frame rate in friends' menus.
- **Fired, outcome not seen:** green drove a story quest in Galatia ("our game runs it there"); "missions kept" ran on each join (1 finished-mission record, 3 custom production orders for Fable); a system waited while everyone there fought (19 times, 0 fleets held each time).
- **Worth watching:** at join check 2 (five minutes in), friends' contacts and blueprints still hadn't reached the host ("nothing new from their game yet for: contacts and blueprints"), 4 times.
- No "Fatal: null" and no crashes in any log.

## Retest (fixed in 0.2.5 to 0.2.7)
- [ ] In a menu (cargo, refit, Esc, F8), your fleet keeps flying only what you last told it. Plot a course, click somewhere else to steer off it, open a menu: the fleet must **not** turn back onto the course. With the course still being followed, it keeps flying it.
- [ ] A Pirate or Pather base destroyed by one player: **everyone** gets a chat line "X destroyed <base>. Its bounty went to them.", including whoever fought alongside them.
- [ ] **Colony patrols in the owner's colour** (0.2.7): in a friend's colony system, the host sees the friend's patrols in the friend's colour, never as "Your ..." fleets. The friend sees their own colony's patrols as their own, not in a pink or other colour faction.
- [ ] **Story fleets, anyone can face them** (0.2.6): with one player driving a story quest (its system, e.g. The Usurpers in Askonia), **another** player engages the quest's fleet. They get the normal fight, not "this is X's mission target". After they win, the quest moves on for everyone, the driver included. There's only one copy of the fleet: no "<player>'s mission target ... in battle with them" left behind. Their log: "is part of the story quest".

## Reported, not found yet
- [ ] **Colony stockpile kept** (0.2.7_1; it came back empty before). A player with a colony that stockpiles resources plays a while, then leaves. The host saves. The player rejoins on a fresh copy: the colony's local resources still hold what it had stockpiled, and so does its storage. Their log: "put back <colony>'s stockpile: N kinds". The host's log: "kept the owner's storage at <colony>: ...; stockpile N kinds".
- [ ] **Salvaged once, gone for everyone** (0.2.7_2): a player joining later into a system another player is running saw an extra research station. Now, once anyone salvages a derelict station, probe or cache, it's gone on every game, even a copy with another id, and even for players who arrive later. The host's log: "<name> in <system> is salvaged: gone on every game". A late player's log: "was salvaged on another game: removed here too". **If an extra one still shows up, note the system, who was running it, and whether it was part of a mission.**
- [ ] **Colony colour follows your mark colour** (0.2.7_2): a player with colonies picks another mark colour (one nobody else has). Within a few seconds, on every other game, their colonies, relays and buoys, station and patrols turn that colour. The host's log: "<player> took another colour: their colonies are faction multisector_captain_N". Each game's log: "multisector_captain_A -> multisector_captain_B: N objects and N fleets moved". A colour someone else already has: nothing changes.
- [x] **Colony crises for a friend:** the host's log showed Fable's meter arriving all session (1 → 293/600). Those updates are only in F6; the first chat line was at 300, so nobody saw one.
- [x] Fable's pirate raid reached the host (log at 300/600: "passed the minor event mark", "Pirate Raid against their colonies in Uruk: assembling"), but only as a bottom-left chat line, which went unseen.
- [ ] **Crisis in the intel screen (0.2.7_2):** each player whose meter is known gets an entry "<player>'s colony crises" under Players and Colonies, showing the meter and latest news. Crisis news pops up on the right as an update to it (click it to open). It also comes each time a meter passes another 100 points.
- [x] **Crisis meter kept over leave/join (0.2.8):** still reset in 0.2.7_2 (host saw Fable at 18/600 after the join). Now the saved meter goes into every meter the game starts in the first 10 minutes after a join. **Fable's log** says which case it is: "our colony crisis meter is back: N of 600", "the game started a new colony crisis meter", or "the character file has no colony crisis meter" / "...from another world" (then the meter was never saved: tell me). A crisis operation under way when they left is still lost. **Seen (0.2.8, host log):** Fable left 0.2.7_3 at 478/600 and came back on 0.2.8 at 478/600 (0.2.7_2 had reset it to 18).
- [ ] **No pink fleets of your own on your game (0.2.7_2):** a friend's copy kept the host's routes for their colonies in their colour's faction (patrols, convoy, scavenger, mercenary scout), so pink "Sol Liberati" fleets kept spawning for them. Now their game removes those; their log says "our colour's faction (...) isn't anyone here: N routes and N fleets of it gone". Their colonies' own patrols come in their own colours instead.
- [ ] **Colony reports not repeated on join (0.2.7_2):** a report or event at your colony you've already seen (e.g. "a minor report is flagged for your attention") doesn't come back after leaving and joining. The colony's flags go with it; the owner's log says "<colony>: N flags as we left them". Tell me the exact wording if a dialogue still repeats.
- [x] Comm directory mostly kept in 0.2.7_2, but an officer for hire kept duplicating (host saw Sol Liberati's list grow 1 → 6).
- [x] **No duplicate officers for hire (0.2.8):** officers and admins for hire aren't copied any more (each game makes its own), and stray copies are removed from colony comm directories ("... N gone"). **Seen (0.2.8, host log):** the host's copy of Sol Liberati: "0 added, 7 gone, 3 in all" (the old duplicates removed, none added); Dazog's Fist the same. The officers' side on a friend's game still to see.
- [x] **Every player's faction in the Factions list (0.2.8):** every player who joins gets their own faction (colonies or not), kept while they're away. Intel → Factions shows each other player's faction under the name and flag they chose, with MultiSector's own description; never your own. 0.2.7_2 only gave one to players with colonies, so Fable saw nobody's. Host log: "<player>'s faction on other games is multisector_captain_N". **Seen (0.2.8):** the host saw a player's faction listed. One of its people even offered the host a mission: harmless (it runs on the host's game like any NPC mission), but note who offered it and where if it happens again.
- [x] **(0.2.7_2):** Intel → Factions lists each other player's faction under the name and flag they gave it, and not the empty "Player Colonies N" ones. A player's own entry under Players names their faction and crisis meter. **Seen (host, 12 Dec):** the other players' factions are in the list.
- [x] **Battle wreckage pods:** a joiner can open the pod after a shared battle and recover ships. **Seen (host, 12 Dec):** accessible again (one friend couldn't earlier; not seen since).

## Join check: the host verifies each friend's progress (0.2.8)
Only the host's log is needed. The host checks what it already gets from each friend's game (their character file, colony reports, contacts and blueprints), so nothing extra is sent.
- [x] While a friend plays, the host's log has "ledger <player>: <character>, level N, N credits, ... crisis meter N/600; <colony> size N (N buildings, storage N stacks/N ships, stockpile N kinds, N people)" when something new arrives from their game. **Seen (0.2.8, host log):** lines for green and Fable all session.
- [x] A friend leaves and joins again: about a minute after their character is in, the host's log has "join check 1 <player>: all as they left it (...)", and at five minutes "join check 2" (crisis meter, faction and their colonies). **Seen (0.2.8_4, 12 Dec):** checks 1 and 2 ran for Fable and green; "all as they left it" 3 times, and real differences named (a building finished, 2 ships fewer, storage stacks).
- [ ] If anything came back different (character, level, ships, officers and their levels, story points, credits, AI cores, special items, blueprints, contacts, faction standing, where the fleet is, crisis meter, faction name, a colony's size, buildings, queue, storage, stored ships, stockpile, comm directory, admin, AI cores and items in buildings, free port, hazard pay), the host gets a chat line "Join check: <player>'s game isn't as they left it: ...". Write down what it said: each one is a bug to fix.
- [ ] "nothing new from their game yet for: colonies" (or contacts and blueprints) means their game hadn't reported those yet at that check: note it if it shows at check 2.
- [x] The very first join on the new build says "nothing kept from before to compare (first time)": that's expected. **Seen (0.2.8, host log):** for green and Fable, at check 1 and check 2.

## 1. Basics (everyone, the whole session)
- [good probably] Nobody gets "the host ended the session" while the host is still playing.
- [ ] Anyone whose game crashes: does their log end with "the game is closing"? If not, also send any `hs_err_pid*.log` file from the Starsector folder.

## 2. Relays and nav buoys (0.2.3)
Needs a friend with a colony in a system.
- [ ] The friend builds a comm relay or nav buoy in their colony's system, or already has one.
- [ ] The host flies into that system and stays a few minutes.
- [ ] The relay stays the friend's on **both** games (hover it: owner name and colour).
- [x] Any relay that was wrongly taken before: after the owner visits the system it's theirs again (log: "ours again"). **Seen (0.2.8_4, 12 Dec):** Fable's log, "ours again" for their Uruk relay and buoys on each join.

## 3. No armadas in cleared systems (0.2.3)
Needs a Remnant station system (or another place guarded by fleets around a station).
- [good i believe] Two players fly in together. Whoever arrived first fights and destroys several of the station's fleets.
- [x] The other player's log: "fleets lost at ... on another game". **Seen (0.2.8, host log):** "fleets lost at Nexus on another game: 3.0 here now".
- [good i believe] The first player leaves the system. The one who stayed should **not** be surrounded by a fresh full set of fleets.
- [ ] The stayer's log: "N of our hidden fleets removed before showing ours".
- [ ] For comparison: does the same happen at a **pirate base**? That one isn't fixed yet, so just note what you see.

## 4. Colony crises (0.2.3)
Needs a player with colonies whose crisis meter is filling (the "Colony crises" intel).
- [ ] F6 shows that player's line "Colony crises: crisis meter N/600 ..." for the others (it can take a minute).
- [x] When their meter passes the halfway mark, or a crisis operation starts, moves or ends, the others get a chat line in that player's colour. **Seen (0.2.8, host log):** Fable's "passed the minor event mark (308/600)", the meter's reset and each stage of the Diktat attack.
- [ ] A friend who joins on a fresh copy: their crisis meter is **their own**, not the host's. Note: it starts at 0 once for character files from before 0.2.3.

## 5. The census (0.2.4)
- [host's log: 15 census reports; friends' logs still needed] Nothing new to do for the census: just play at least 10–15 minutes in a session and visit a few systems. The lines start with "census:".

## 6. Older items still to confirm
Try any you come across; no need to do them all in one session.

- [ ] Joining a battle with the Apex Aizawa (relic dreadnought): are its missiles visible to the joiner now? The joiner's log says "shots made from its projectile" if the fix kicked in, or "can't show ... shots" if it still failed.
- [ ] Engaging a fleet near a friend's battle: fleets close by are pulled in properly, and nobody else can grab them at the same time.
- [x] Person bounties: each friend gets "Bounty claimed by ..." when someone else claims one (friends' logs: "claimed the bounty on"). Also still to see: one claimed by a friend, one timing out, a friend joining late still sees them. **Seen (0.2.8_4, 12 Dec):** Fable claimed 6; green's log has "Fable claimed the bounty on ...; ended here". Still to see: one claimed by the host.
- [ ] Crashes: does "Fatal: null" still happen? If it does, send the log (and any `hs_err_pid` file). None on the host so far.

**Characters and saves**
- [dont know how to test as they just auto resume their fleet even if we change name] Trying to join with a character someone else is already using is refused.
- [dont know how to test as they just auto resume their fleet even if we change name] Picking your character on a different PC works.
- [works, but sometimes says "not restored". **Next time: copy the exact message** (it's in the launcher, not the game log), and whether the game was running then] "Restore character..." works.
- [ ] The updater: its error messages make sense if something goes wrong (no connection, etc.).

**Story**
- [ ] The shared sector story: quests show for everyone, the "finished by" label, rewards to claim (F6), completion experience.
- [ ] The player driving a story quest runs its system for others there.

**Nexerelin**
- [ ] War fleets (invasions, raids) show near friends, can be fought by them, and losses weaken the operation (an invasion can fail).
- [ ] A friend's raids and bombardments reach the host's world.

## 7. Playing without a colony owner
One player with colonies stays offline; the rest play on with the host. With the host's default setting (`protectOfflineColonies` on), this is what should happen while they're away:
- [so far so good] Nothing attacks them: no invasions, raids, bombardments or blockades by NPC factions. (The host's game sets their faction at peace with everyone while they're offline.) **Note anything that does attack them anyway**, and what it was.
- [ ] The colonies stand still: size, stability and construction don't change on the host's game, and they earn no income for the owner meanwhile.
- [ ] Their colony crisis meter doesn't move (it only runs on their own game), so no crisis fleets go for them.
- [ ] Their relays and nav buoys stay theirs, even when the host's patrols pass through (the 0.2.3 fix).
- [tested previously but not the nav buoy one yet] When they come back (fresh copy from the host): their colonies are theirs again, as they left them (their log: "put back <colony> as we left it"), and their faction is at war with the usual factions again.
- [ ] Anything that happened to their colonies while they were away shows up for them when they return (only if something got through; with protection on there shouldn't be anything).

## Joiners' battle orders stick (0.2.7_3)
- [ ] In a joint battle, a joiner orders one of their ships to attack an enemy ship. It stays on that enemy until the enemy dies or they change the order, and doesn't wander off to a capture point.
- [ ] They order a point captured: one of their ships goes and takes it.
- [ ] (0.2.8) No wobbling: a joiner's ship on an order doesn't keep turning towards a capture point and back. The leader's log may show "the ally AI moved <ship> to ...; put straight back on <name>'s ...", at most every 10 s per ship.
- [ ] If a ship still wanders off: the leader's log has "the ally AI moved <ship> to ..." and the joiner's has "the game here moved ship #N to ...". Send both.

## Other players' fleet names (0.2.8)
- [ ] Hover over another player's fleet: it reads "<their name>'s fleet", without your own faction's name in front (it used to say e.g. "Lmsonia green's fleet" once the host had named their faction).

## Routes keep up after battles and menus (0.2.8)
- [x] The host fights a battle of a few minutes. Afterwards the host's log has "the date jumped N days: M routes moved on by it". **Seen (0.2.8, host log):** after each of the host's battles; 2:16, 4:46 and 5:27 of fighting moved the world on 29, 66 and 76 days.
- [x] A friend spends a while in a market or the refit screen: the same line in their log, with small jumps. **Seen (0.2.8_4, 12 Dec):** green's log, "the date jumped N days: M routes moved on by it".
- [ ] Nothing odd after a long battle: no burst of fleets appearing around you, no fleet jumping across the map.

## Missions, crises and production kept over a rejoin (0.2.8_1)
- [ ] **A beaten colony crisis stays beaten.** A friend beats a crisis attack (it shows "over: called off" in the host's log). They leave and rejoin: their log says "our colony crisis outcomes are back: {$defeatedDiktatAttack=true...}", and that faction never attacks again. While the attack is on, the host's log shows "... N% of its strength left (beaten below 33%)"; when another player fights one of its fleets, the owner's log says "our colony crisis: ...". If it isn't beaten, send the owner's and the fighter's logs.
- [ ] **Custom production on a friend's game.** On a fresh copy, open Intel > Production: the gathering point is one of the friend's own colonies, not the host's (their log: "custom production now delivered to ..."). Order something, let a month end: it arrives in that colony's storage and is charged. Then leave and rejoin before it's built: the order is still in the queue (log: "missions kept: ..., N custom production orders").
- [ ] A friend with a production contract (a contact's "produce X units of Y" job) leaves and rejoins: it's back in their intel (Missions), with the same monthly pay and months left. Their log has "missions kept: ... 1 production contract".
- [ ] At the next month's end, its pay is in their monthly report under the colonies.
- [ ] A friend finishes a contact's mission, leaves and rejoins: that contact still offers follow-up work as before, and a one-time mission they finished isn't offered again.
- [ ] A friend with a delivery (bar delivery, procurement or smuggling run) leaves and rejoins: it's back in Missions. Opening the destination's market with the goods pays the reward and takes the goods.
- [ ] A friend with a contact's bounty leaves and rejoins: the target fleet is back where it was, with the same ships. Beating it pays the reward. Log: "kept bounty ...: its target fleet is back".
- [ ] A friend with a mission in progress opens the Esc menu: a chat line names it and says it won't be kept if they leave.

## Paused time doesn't race ahead (0.2.8_2)
- [ ] **The host's battles don't slow the world (0.2.8_3).** The host fast-forwards, then fights: friends' world keeps its speed through the battle. (0.2.8_2 stopped the host's fast-forward at the battle's start, which slowed everyone: taken back out.)
- [ ] **Long battles split their paused days by month.** After a host battle that skips more than a month, the "month's end" lines never say more days paused than the month has (0.2.8 logged "Paused 59 of 31 days" and "88 of 31").
- [ ] **A guarded place's losses aren't re-announced.** "fleets lost at <place>: ..., told everyone" only after a real fight there, not the same numbers again every half-minute (0.2.8 repeated "Nexus: 2.6 (was 2.1)" three times in two minutes).
- [x] **Paused time holds the crisis meter.** With a colony crisis meter going, stay docked or in a menu for a few days of shared time: the log says "colony crisis meter held at N ..." and Intel shows the same value as before. On the map it climbs as usual. **Seen (0.2.8_4, 12 Dec):** host log, "colony crisis meter held at 260 for the 1 tick(s) of paused time".
- [ ] **A system waits while everyone in it fights (alone counts).** Alone in a system with a crisis attack or other fleets coming in, fight one fleet: after the battle the log's catch-up line ends "N in or bound for <system> waited with us", and the next fleets are where they were before the battle. With another player in the same system, nothing is held.
  - Spending a while in a menu or docked (no battle) holds nothing: that catch-up line has no "waited with us".
- [ ] **A system where everyone is fighting waits too.** Two players in one system each start a battle at about the same time: when each comes back, the catch-up line ends "waited with us (everyone there was fighting)". If one of them stays on the map instead, the other's line doesn't say it.

## Restored character keeps its blueprints (0.2.8_3)
- [ ] A friend uses Restore character... in the launcher and joins: within a minute their blueprints and contacts are theirs again (chat: "Your contacts and blueprints in this world are back (from the host)"; their log: "this copy had no record of ours; took the host's"). 12 Dec, 0.2.8_2: Fable's copy had none of theirs, the host refused it ("sent an older progress record (1, kept 57)"), and Fable played on with the host's blueprints. The host's record of theirs was kept safe.

## No tariffs at each other's colonies (0.2.8_3)
- [ ] A friend trades at the host's colony: no tariff, the same as the host trading at a friend's colony (before, only the friends' colonies were tariff-free, by accident).

## Fleet doctrine kept (next build, not released)
- [x] A friend changes their fleet doctrine (composition, quality, aggression, priority ships), plays a minute, leaves and rejoins: it's as they left it (their log: "our fleet doctrine is back"). Before, a friend's doctrine was the host's after every join. **Seen (0.2.8_4, 12 Dec):** Fable's log, "our fleet doctrine is back (7 priority picks)".

## Paused days counted by date (next build, not released)
- [x] After a long host battle (weeks of world time), each "month's end: N days paused last month" line is at most that month's length, and a month you spent flying afterwards shows only the days really paused. 12 Dec, 0.2.8_3: an 89.6-day battle was counted as 11.7 + 34 + 50 + 39 days, and the month after it (spent flying) paid 0%. **Seen (0.2.8_4, 12 Dec):** host log, highest 30.3 days in a month (0.2.8_3 had up to 174 of 31).

## After the session
- Everyone sends their logs.
- Write down anything that felt wrong even if it's not on this list. That's the most useful part.

## Crisis news with a "%" (0.2.8_4)
- [ ] (next build) The chat line for that news shows as well, with no "couldn't apply a world change (crisis)" in anyone's log: green's 0.2.8_4 still failed there on "below 33%)".

- [ ] When a friend's crisis attack updates ("100% of its strength left"), the notice shows and the F6 entry opens. No "couldn't apply a world change (crisis): UnknownFormatConversionException" in the host's log.

## Friends' logs reach the host (0.2.8_4)

- [x] A friend joins: they see "Your MultiSector log lines go to the host" in chat. Within a minute, `D:\Starsector\saves\common\multisector_log_<their name>.data` exists on the host's PC and grows. **Seen (0.2.8_4, 12 Dec):** Fable's and green's files arrived and grew all session.
- [ ] A friend's game crashes or they play offline, then rejoin: the host's file has a "==== not sent from an earlier session on this PC" block with the lines from then.

## Frame rate in menus (next build, not released)

- [ ] A friend sits in refit (or cargo, intel, docked at a market) while the host plays: the frame rate stays as smooth as on the map. Once every game day or so there may be one tiny hitch, no steady drop.

## Friends' colonies not attacked out of nothing (next build, not released)

- [ ] The host fights a battle or sits in a menu for a while, while a friend's colony has a disrupted industry. Afterwards the friend gets no "Your colony ... was attacked on the host's game" message, and the host's log has no "was hit here" lines for it, unless an NPC fleet really attacked it on the host's game.

## The host's relays stay the host's (next build, not released)
- [ ] A friend flies into the host's system with a comm relay, nav buoy or sensor array the host owns: nothing changes hands on either game.
- [ ] On the friend's game, the host's relays show in the host's colour (not as the friend's own). The friend's log may say "objectives put back to their owners on the host's game: ..." once after joining.
- [ ] The friend's own relays (e.g. in their home system) stay theirs on every game.
- [ ] A relay taken by hand in its dialog still changes hands and stays changed.
