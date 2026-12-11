package multisector.sync;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import multisector.net.Session;

import java.util.List;

/**
 * In every combat (registered in {@code data/config/settings.json}): when
 * it's a campaign battle of ours during a multiplayer session, runs
 * {@link JointCombat.Leader} so other players can join it once it's under
 * way. Not in simulations, missions, or our own view of a friend's battle.
 * The battle's set-up is left entirely to the game and other mods.
 */
public final class JointCombatHook extends BaseEveryFrameCombatPlugin {

    private CombatEngineAPI engine;
    private JointCombat.Leader leader;
    private boolean decided;

    @Override
    public void init(CombatEngineAPI engine) {
        this.engine = engine;
    }

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        if (engine == null) return;
        // The main menu's background battle: no world is open here, so a session of ours is over.
        if (Global.getCurrentState() == GameState.TITLE) {
            Session.get().worldClosed();
            return;
        }
        // A battle in the campaign (ours, or our view of a friend's): our world is still open.
        if (engine.isInCampaign() || engine.isInCampaignSim() || JointCombat.isViewing()) {
            Session.get().gameAlive();
            if (Session.get().isActive()) DockedTime.fighting(); // our time is paused while we fight
            // Our fast-forward ends when our battle starts, as it does in single player. Before (0.2.8), the shared
            // clock kept our 2x on for the whole battle: no campaign frame runs here to switch it off, so a
            // five-minute battle moved the world on 76 days.
            if (Session.get().isActive()) {
                multisector.net.SharedClock clock = Session.get().getSharedClock();
                if (clock != null && clock.isFast() && clock.getFastBy() == Session.get().getMyId()) {
                    clock.setFast(false, 1f, -1, System.nanoTime());
                    Global.getLogger(JointCombatHook.class).info("[MultiSector] our fast-forward stopped: we're in a battle");
                }
            }
        }
        if (!decided) {
            decided = true; // plugins are all set up by the first frame, our view's included
            if (checkpoint()) SessionGuard.battleStarting(); // a crash in battle loses only the battle
            if (leads()) {
                leader = new JointCombat.Leader();
                leader.init(engine);
            }
        }
        if (leader != null) leader.advance(amount, events);
        if (Session.get().isActive()) PauseEverywhere.combatFrame(engine);
        if (engine.isInCampaign() && !engine.isInCampaignSim() && !JointCombat.isViewing()) {
            NpcSync.answerLocksInCombat(Session.get()); // friends can still fight elsewhere in our system
        }
    }

    @Override
    public void renderInWorldCoords(ViewportAPI viewport) {
        if (leader != null) leader.renderInWorldCoords(viewport);
    }

    /** A campaign battle of ours, or our view of a friend's, during a session (not simulations or missions). */
    private boolean checkpoint() {
        try {
            if (!Session.get().isActive() || engine.isSimulation() || engine.isMission() || engine.isInCampaignSim()) return false;
            return engine.isInCampaign() || JointCombat.isViewing();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean leads() {
        try {
            if (!Session.get().isActive()) return false;
            if (engine.isSimulation() || engine.isMission() || !engine.isInCampaign() || engine.isInCampaignSim()) return false;
            if (JointCombat.isViewing()) return false; // our view of a friend's battle: theirs to lead
            CampaignFleetAPI me = Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
            return me != null && me.getBattle() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
