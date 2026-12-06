# MultiSector 0.2.4: test session checklist

Everyone on **0.2.4** (check the version in the launcher). After the session, everyone sends their logs the usual way. Note who was host, and roughly when anything odd happened. The log lines below are in `starsector.log`; search for the text in quotes.

Tick what worked, cross what didn't, and add a line about what you saw.

## 1. Basics (everyone, the whole session)
- [ ] Everyone joins and gets in as their own character.
- [ ] Chat: press **Enter** on the map, type, press **Enter**. The line shows for everyone and the window closes. **Esc** closes without sending.
- [ ] F6 (players window) opens, shows everyone, and **Open chat** works from there.
- [ ] Nobody gets "the host ended the session" while the host is still playing.
- [ ] Anyone whose game crashes: does their log end with "the game is closing"? If not, also send any `hs_err_pid*.log` file from the Starsector folder.

## 2. Relays and nav buoys (0.2.3)
Needs a friend with a colony in a system.
- [ ] The friend builds a comm relay or nav buoy in their colony's system, or already has one.
- [ ] The host flies into that system and stays a few minutes.
- [ ] The relay stays the friend's on **both** games (hover it: owner name and colour).
- [ ] Host's log: "tried to take over ... left as it was" may appear. That's the fix working.
- [ ] Any relay that was wrongly taken before: after the owner visits the system it's theirs again (log: "ours again").

## 3. No armadas in cleared systems (0.2.3)
Needs a Remnant station system (or another place guarded by fleets around a station).
- [ ] Two players fly in together. Whoever arrived first fights and destroys several of the station's fleets.
- [ ] The other player's log: "fleets lost at ... on another game".
- [ ] The first player leaves the system. The one who stayed should **not** be surrounded by a fresh full set of fleets.
- [ ] The stayer's log: "N of our hidden fleets removed before showing ours".
- [ ] For comparison: does the same happen at a **pirate base**? That one isn't fixed yet, so just note what you see.

## 4. Colony crises (0.2.3)
Needs a player with colonies whose crisis meter is filling (the "Colony crises" intel).
- [ ] F6 shows that player's line "Colony crises: crisis meter N/600 ..." for the others (it can take a minute).
- [ ] When their meter passes the halfway mark, or a crisis operation starts, moves or ends, the others get a chat line in that player's colour.
- [ ] A friend who joins on a fresh copy: their crisis meter is **their own**, not the host's. Note: it starts at 0 once for character files from before 0.2.3.

## 5. Fleets and the census (0.2.4)
- [ ] Two players in one system: patrols look and move the same on both games (same name, same place).
- [ ] Nothing new to do for the census: just play at least 10–15 minutes in a session and visit a few systems. The lines start with "census:".

## 6. Older items still to confirm
From the 0.2.1 list. Try any you come across:
- [ ] A commission carries over: take one, save, rejoin, and it's still there.
- [ ] Ctrl+Space pauses the map for everyone, while battles go on.
- [ ] Month end: the "paused N of M days" money message appears when you spent time docked or in menus.
- [ ] Joint battles: a friend joins your battle, the objectives show for them, and rewards are shared by damage.
- [ ] Joining a battle with the Apex Aizawa (relic dreadnought): are its missiles visible to the joiner now? The joiner's log says "shots made from its projectile" if the fix kicked in, or "can't show ... shots" if it still failed.

## After the session
- Everyone sends their logs.
- Write down anything that felt wrong even if it's not on this list. That's the most useful part.
