package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.econ.CommoditySpecAPI;
import com.fs.starfarer.api.campaign.econ.MonthlyReport;
import com.fs.starfarer.api.campaign.listeners.EconomyTickListener;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin.ListInfoMode;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.missions.CommodityProductionMission;
import com.fs.starfarer.api.impl.campaign.shared.SharedData;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.awt.Color;
import java.util.Set;

/**
 * A friend's commodity production contract, brought back after a rejoin
 * ({@link MissionsKept}). The game's own contract ({@code CommodityProductionMission})
 * lives in the friend's copy only, so a fresh copy doesn't have it. This
 * stands in for it with the same terms: while waiting, it starts paying once
 * one of their colonies produces the amount (by the deadline the contract
 * had left); while paying, it pays the same each month, in the colonies'
 * part of the monthly report, and counts the months down as the game's
 * does (every month's end).
 *
 * <p>Only ever on a friend's own game. Its terms travel in their world-bound
 * record, and it's made again from them on each fresh copy.
 */
public final class KeptContract extends BaseIntelPlugin implements EconomyTickListener {

    private static final Logger log = Global.getLogger(KeptContract.class);

    private final String uid;
    private final String commodity;
    private final int needed;
    private final int monthly;
    private int months;
    private boolean paying;
    private float daysLeft; // to start producing, as of asOf (waiting only)
    private long asOf;
    private final String contact;

    KeptContract(JSONObject j) {
        uid = j.optString("uid");
        commodity = j.optString("commodity");
        needed = j.optInt("needed");
        monthly = j.optInt("monthly");
        months = j.optInt("months");
        paying = "PAYING".equals(j.optString("stage"));
        daysLeft = (float) j.optDouble("daysLeft", 0);
        asOf = Global.getSector().getClock().getTimestamp();
        contact = j.optString("contact", "");
    }

    static boolean valid(JSONObject j) {
        String st = j.optString("stage");
        return !j.optString("uid").isEmpty() && j.optInt("monthly") > 0 && j.optInt("needed") > 0
                && Global.getSettings().getCommoditySpec(j.optString("commodity")) != null
                && ("PAYING".equals(st) || "WAITING".equals(st));
    }

    void start() {
        Global.getSector().getIntelManager().addIntel(this, true);
        Global.getSector().getListenerManager().addListener(this);
    }

    String uid() {
        return uid;
    }

    JSONObject toJson() throws Exception {
        JSONObject j = new JSONObject().put("uid", uid).put("commodity", commodity).put("needed", needed)
                .put("monthly", monthly).put("months", months).put("stage", paying ? "PAYING" : "WAITING")
                .put("contact", contact).put("kept", true);
        if (!paying) j.put("daysLeft", Math.round(daysToStart() * 10) / 10.0);
        return j;
    }

    private float daysToStart() {
        return daysLeft - Global.getSector().getClock().getElapsedDaysSince(asOf);
    }

    private CommoditySpecAPI spec() {
        return Global.getSettings().getCommoditySpec(commodity);
    }

    private String commodityName() {
        CommoditySpecAPI s = spec();
        return s == null ? commodity : s.getLowerCaseName();
    }

    // ---------------------------------------------------------------- the economy

    @Override
    public void reportEconomyTick(int iterIndex) {
        if (isEnding() || isEnded()) return;
        if (!paying) {
            if (CommodityProductionMission.isPlayerProducing(commodity, needed)) {
                paying = true;
                say("Your production contract for " + needed + " " + commodityName() + " is paying now: "
                        + Misc.getDGSCredits(monthly) + " a month for " + months + " months.");
                if (months <= 0) finish(true);
            } else if (daysToStart() <= 0) {
                finish(false);
            }
            return;
        }
        int numIter = (int) Global.getSettings().getFloat("economyIterPerMonth");
        MonthlyReport report = SharedData.getData().getCurrentReport();
        MonthlyReport.FDNode colonies = report.getNode(MonthlyReport.OUTPOSTS);
        MonthlyReport.FDNode node = report.getNode(colonies, "multisector_contract_" + uid);
        node.income += monthly / (float) numIter;
        node.name = "Production contract: " + commodityName();
        CommoditySpecAPI s = spec();
        if (s != null) node.icon = s.getIconName();
    }

    @Override
    public void reportEconomyMonthEnd() {
        if (isEnding() || isEnded()) return;
        months--; // the game's contract counts every month's end down, waiting or not
        if (paying && months <= 0) finish(true);
    }

    private void finish(boolean done) {
        Global.getSector().getListenerManager().removeListener(this);
        if (done) say("Your production contract for " + commodityName() + " is complete.");
        else say("Your production contract for " + commodityName() + " ran out: no colony produced "
                + needed + " in time.");
        log.info("[MultiSector] kept production contract " + uid + " (" + commodity + ") "
                + (done ? "completed" : "failed"));
        endAfterDelay();
    }

    private static void say(String text) {
        try {
            Session.get().notice(text);
        } catch (RuntimeException e) {
            log.info("[MultiSector] " + text);
        }
    }

    // ---------------------------------------------------------------- intel screen

    @Override
    protected String getName() {
        String n = "Production contract: " + Misc.ucFirst(commodityName());
        if (isEnding() || isEnded()) n += " - Ended";
        return n;
    }

    @Override
    protected void addBulletPoints(TooltipMakerAPI info, ListInfoMode mode, boolean isUpdate, Color tc, float initPad) {
        Color h = Misc.getHighlightColor();
        if (paying) {
            info.addPara("Receiving %s per month", initPad, tc, h, Misc.getDGSCredits(monthly));
            info.addPara("Months remaining: %s", 0f, tc, h, "" + Math.max(0, months));
        } else {
            info.addPara("Produce %s units to start", initPad, tc, h, "" + needed);
            info.addPara("%s days left to start", 0f, tc, h, "" + Math.max(0, Math.round(daysToStart())));
        }
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        Color h = Misc.getHighlightColor();
        float opad = 10f;
        CommoditySpecAPI s = spec();
        if (s != null) info.addImage(s.getIconName(), width, 80f, 0f);
        String who = contact.isEmpty() ? "a contact" : contact;
        info.addPara("Your contract with " + who + ": produce at least %s units of " + commodityName()
                + " at one of your colonies, for %s per month.", opad, h, "" + needed, Misc.getDGSCredits(monthly));
        addBulletPoints(info, ListInfoMode.IN_DESC);
        info.addPara("Kept from before you rejoined. The game's own contract lives only in the copy it was taken in, "
                + "so MultiSector keeps its terms and pays them here.", Misc.getGrayColor(), opad);
    }

    @Override
    public String getIcon() {
        CommoditySpecAPI s = spec();
        return s == null ? null : s.getIconName();
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = super.getIntelTags(map);
        tags.add(Tags.INTEL_MISSIONS);
        tags.add(Tags.INTEL_ACCEPTED);
        return tags;
    }
}
