package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.RetirementScript;

/**
 * Turns off retirement. The forced kind (Extended mode, after 25-30 cycles)
 * is off through "ext_retirementMinCycles":0 in our settings.json. This takes
 * away the optional kind: the Historian's "I've been thinking about
 * retiring..." starts the retirement dialog through RetirementScript.get(),
 * and does nothing when that returns null.
 *
 * Only the memory reference is removed. The script stays in the sector, so
 * the core plugin doesn't add a fresh one on the next load, and on its own
 * it's inert: retirement is disabled and nothing else can trigger it.
 *
 * Runs on the first frame, after every mod and core plugin has finished
 * loading, so it doesn't matter which of them set the reference up.
 */
public class NoRetirement implements EveryFrameScript {

    private boolean done;

    @Override
    public void advance(float amount) {
        if (done) return;
        done = true;
        MemoryAPI mem = Global.getSector().getMemoryWithoutUpdate();
        if (mem.contains(RetirementScript.KEY)) {
            mem.unset(RetirementScript.KEY);
            Global.getLogger(NoRetirement.class).info("[MultiSector] retirement turned off");
        }
    }

    @Override
    public boolean isDone() {
        return done;
    }

    @Override
    public boolean runWhilePaused() {
        return true;
    }
}
