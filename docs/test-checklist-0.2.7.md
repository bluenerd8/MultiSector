# MultiSector 0.2.7: test session checklist

Everyone on **0.2.7** or newer (hot updates are 0.2.7_1, 0.2.7_2 ...) (check the version in the launcher). After the session, everyone sends their logs the usual way. Note who was host, and roughly when anything odd happened. The log lines below are in `starsector.log`; search for the text in quotes.

Tick what worked, cross what didn't, and add a line about what you saw. Items confirmed in the first session have been taken off the list.

## Results so far (first session, host's log checked)
- No MultiSector warnings or errors in the host's log, and no "Fatal: null".
- Fixed since, to retest in 0.2.5 to 0.2.7 (see **Retest** below): the fleet resuming its course in menus, and no notice for a base destroyed by someone else.
- Still needed: the **friends' logs** (census, crises, "fleets lost at", "hidden fleets removed", bounty notices, Aizawa missiles), and the exact wording of the "not restored" message from Restore character.

## Retest (fixed in 0.2.5 to 0.2.7)
- [ ] In a menu (cargo, refit, Esc, F8), your fleet keeps flying only what you last told it. Plot a course, click somewhere else to steer off it, open a menu: the fleet must **not** turn back onto the course. With the course still being followed, it keeps flying it.
- [ ] A Pirate or Pather base destroyed by one player: **everyone** gets a chat line "X destroyed <base>. Its bounty went to them.", including whoever fought alongside them.
- [ ] **Colony patrols in the owner's colour** (0.2.7): in a friend's colony system, the host sees the friend's patrols in the friend's colour, never as "Your ..." fleets. The friend sees their own colony's patrols as their own, not in a pink or other colour faction.
- [ ] **Story fleets, anyone can face them** (0.2.6): with one player driving a story quest (its system, e.g. The Usurpers in Askonia), **another** player engages the quest's fleet. They get the normal fight, not "this is X's mission target". After they win, the quest moves on for everyone, the driver included. There's only one copy of the fleet: no "<player>'s mission target ... in battle with them" left behind. Their log: "is part of the story quest".

## Reported, not found yet
- [ ] **Colony stockpile kept** (0.2.7_1; it came back empty before). A player with a colony that stockpiles resources plays a while, then leaves. The host saves. The player rejoins on a fresh copy: the colony's local resources still hold what it had stockpiled, and so does its storage. Their log: "put back <colony>'s stockpile: N kinds". The host's log: "kept the owner's storage at <colony>: ...; stockpile N kinds".
- [ ] **Colony crises for a friend:** the host's log now shows "<player>'s colony crises: crisis meter N/600" when a friend's meter reaches it (0.2.7_1). Nothing about Fable's meter has shown up on the host so far.

## 1. Basics (everyone, the whole session)
- [good probably] Nobody gets "the host ended the session" while the host is still playing.
- [ ] Anyone whose game crashes: does their log end with "the game is closing"? If not, also send any `hs_err_pid*.log` file from the Starsector folder.

## 2. Relays and nav buoys (0.2.3)
Needs a friend with a colony in a system.
- [ ] The friend builds a comm relay or nav buoy in their colony's system, or already has one.
- [ ] The host flies into that system and stays a few minutes.
- [ ] The relay stays the friend's on **both** games (hover it: owner name and colour).
- [ ] Any relay that was wrongly taken before: after the owner visits the system it's theirs again (log: "ours again").

## 3. No armadas in cleared systems (0.2.3)
Needs a Remnant station system (or another place guarded by fleets around a station).
- [good i believe] Two players fly in together. Whoever arrived first fights and destroys several of the station's fleets.
- [ ] The other player's log: "fleets lost at ... on another game".
- [good i believe] The first player leaves the system. The one who stayed should **not** be surrounded by a fresh full set of fleets.
- [ ] The stayer's log: "N of our hidden fleets removed before showing ours".
- [ ] For comparison: does the same happen at a **pirate base**? That one isn't fixed yet, so just note what you see.

## 4. Colony crises (0.2.3)
Needs a player with colonies whose crisis meter is filling (the "Colony crises" intel).
- [ ] F6 shows that player's line "Colony crises: crisis meter N/600 ..." for the others (it can take a minute).
- [ ] When their meter passes the halfway mark, or a crisis operation starts, moves or ends, the others get a chat line in that player's colour.
- [ ] A friend who joins on a fresh copy: their crisis meter is **their own**, not the host's. Note: it starts at 0 once for character files from before 0.2.3.

## 5. The census (0.2.4)
- [host's log: 15 census reports; friends' logs still needed] Nothing new to do for the census: just play at least 10–15 minutes in a session and visit a few systems. The lines start with "census:".

## 6. Older items still to confirm
Try any you come across; no need to do them all in one session.

- [ ] Joining a battle with the Apex Aizawa (relic dreadnought): are its missiles visible to the joiner now? The joiner's log says "shots made from its projectile" if the fix kicked in, or "can't show ... shots" if it still failed.
- [ ] Engaging a fleet near a friend's battle: fleets close by are pulled in properly, and nobody else can grab them at the same time.
- [ ] Person bounties: each friend gets "Bounty claimed by ..." when someone else claims one (friends' logs: "claimed the bounty on"). Also still to see: one claimed by a friend, one timing out, a friend joining late still sees them.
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

## After the session
- Everyone sends their logs.
- Write down anything that felt wrong even if it's not on this list. That's the most useful part.
