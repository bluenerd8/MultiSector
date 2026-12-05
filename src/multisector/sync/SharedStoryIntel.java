package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;
import org.json.JSONObject;

import java.awt.Color;
import java.util.Set;

/**
 * A story quest someone in the session is on, in every player's intel ({@link StoryQuests}): what it is, who
 * started it, where it stands and where it's happening. Anyone can go there and take part. Shown from the host's
 * record; hidden on a game that has the quest itself (the game's own entry says more).
 */
public final class SharedStoryIntel extends BaseIntelPlugin {

    static final String TAG = "MultiSector story";

    private final String id;
    private String name = "", startedBy = "", startedAt = "", step = "", stage = "", lastBy = "", icon;
    private String entityId = "", systemId = "", place = "";
    /** Everyone the host has down as taking part (they'd get its completion experience). */
    private String parts = "";
    private boolean done, failed;

    SharedStoryIntel(String id) {
        this.id = id;
    }

    String getId() {
        return id;
    }

    boolean isFinished() {
        return done || failed;
    }

    /** The host's record of it. True if where it stands changed. */
    boolean update(JSONObject q) {
        String before = stage + "|" + step + "|" + done + "|" + failed;
        name = q.optString("name", name);
        startedBy = q.optString("startedBy", startedBy);
        startedAt = q.optString("startedAt", startedAt);
        step = q.optString("step", "");
        stage = q.optString("stage", "");
        lastBy = q.optString("by", "");
        icon = q.optString("icon", null);
        entityId = q.optString("entity", "");
        systemId = q.optString("system", "");
        place = q.optString("place", "");
        org.json.JSONArray a = q.optJSONArray("parts");
        StringBuilder b = new StringBuilder();
        for (int i = 0; a != null && i < a.length(); i++) b.append(i == 0 ? "" : ", ").append(a.optString(i));
        parts = b.toString();
        done = q.optBoolean("done");
        failed = q.optBoolean("failed");
        return !before.equals(stage + "|" + step + "|" + done + "|" + failed);
    }

    @Override
    public String getName() {
        return name + (done ? " - Completed" : failed ? " - Failed" : "");
    }

    @Override
    public String getSmallDescriptionTitle() {
        return getName();
    }

    @Override
    public String getIcon() {
        if (icon != null && !icon.isEmpty()) return icon;
        return Global.getSector().getPlayerFaction().getCrest();
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = super.getIntelTags(map);
        tags.add(Tags.INTEL_STORY);
        tags.add(TAG);
        return tags;
    }

    @Override
    public SectorEntityToken getMapLocation(SectorMapAPI map) {
        if (isFinished()) return null;
        SectorEntityToken e = entityId.isEmpty() ? null : Global.getSector().getEntityById(entityId);
        if (e != null && e.getContainingLocation() != null) return e;
        LocationAPI l = systemId.isEmpty() ? null : Global.getSector().getStarSystem(systemId);
        if (l == null) {
            for (StarSystemAPI s : Global.getSector().getStarSystems()) {
                if (s.getId().equals(systemId)) {
                    l = s;
                    break;
                }
            }
        }
        return l instanceof StarSystemAPI ? ((StarSystemAPI) l).getCenter() : null;
    }

    @Override
    public void createIntelInfo(TooltipMakerAPI info, ListInfoMode mode) {
        Color tc = getBulletColorForMode(mode);
        info.addPara(getName(), getTitleColor(mode), 0f);
        bullet(info);
        if (!isFinished() && !step.isEmpty()) info.addPara(step, 3f, tc);
        else if (!isFinished() && !place.isEmpty()) info.addPara("At %s", 3f, tc, Misc.getHighlightColor(), place);
        unindent(info);
        // A small tag: whose quest this is.
        if (!startedBy.isEmpty()) {
            Color g = Misc.getGrayColor();
            info.addPara("  by %s", 0f, g, Misc.scaleAlpha(Misc.getHighlightColor(), 0.7f), startedBy);
        }
    }

    @Override
    public boolean hasSmallDescription() {
        return true;
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        float opad = 10f;
        Color h = Misc.getHighlightColor();
        info.addPara("Part of this sector's story, shared by everyone playing in it.", opad);
        if (!startedBy.isEmpty()) {
            info.addPara("%s began it" + (startedAt.isEmpty() ? "." : " on " + startedAt + "."), opad, h, startedBy);
        }
        if (!parts.isEmpty()) info.addPara("Taking part: %s.", opad, Misc.getGrayColor(), h, parts);
        if (done) {
            info.addPara("It has been completed" + (lastBy.isEmpty() ? "." : ", last by %s."), opad, h, lastBy);
            info.addPara("If its final reward is shared, claim it in the players window (F6).", opad, Misc.getGrayColor());
            return;
        }
        if (failed) {
            info.addPara("It has failed.", opad);
            return;
        }
        if (!step.isEmpty()) info.addPara(step, opad);
        else if (!stage.isEmpty()) info.addPara("Current stage: %s.", opad, h, stage);
        if (!place.isEmpty()) info.addPara("Where it's happening: %s.", opad, h, place);
        if (!lastBy.isEmpty()) info.addPara("Last progress by %s.", opad, h, lastBy);
        info.addPara("Anyone can take part: go there, or join the fight when it comes to one. "
                + "Whoever gets a step done moves the story on for everyone.", opad, Misc.getGrayColor());
    }

    @Override
    public boolean shouldRemoveIntel() {
        return false;
    }
}
