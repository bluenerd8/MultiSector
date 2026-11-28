package multisector.sync;

import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CoreUIAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin;

/**
 * The "Recovery Corp" tab ({@link RecoveryCorp}): the company's hold, the same
 * at every market, in the trade screen (cargo) and the fleet screen (ships).
 * Everything at its worth plus a 50% service fee (the tariff); nothing can be
 * sold to it, and it never restocks.
 */
public class RecoveryCorpSubmarket extends BaseSubmarketPlugin {

    @Override
    public void init(SubmarketAPI submarket) {
        super.init(submarket);
    }

    @Override
    public CargoAPI getCargo() {
        return RecoveryCorp.hold();
    }

    @Override
    public CargoAPI getCargoNullOk() {
        return RecoveryCorp.hold();
    }

    @Override
    public void updateCargoPrePlayerInteraction() {
        // Only ever what came out of our wrecks.
    }

    @Override
    public float getTariff() {
        return RecoveryCorp.FEE;
    }

    @Override
    public boolean isEnabled(CoreUIAPI ui) {
        return true; // they don't care about your transponder
    }

    @Override
    public boolean isParticipatesInEconomy() {
        return false;
    }

    @Override
    public boolean isIllegalOnSubmarket(String commodityId, TransferAction action) {
        return action == TransferAction.PLAYER_SELL;
    }

    @Override
    public boolean isIllegalOnSubmarket(CargoStackAPI stack, TransferAction action) {
        return action == TransferAction.PLAYER_SELL;
    }

    @Override
    public boolean isIllegalOnSubmarket(FleetMemberAPI member, TransferAction action) {
        return action == TransferAction.PLAYER_SELL;
    }

    @Override
    public String getIllegalTransferText(CargoStackAPI stack, TransferAction action) {
        return "The Recovery Corp only sells back what it pulled from your wreck";
    }

    @Override
    public String getIllegalTransferText(FleetMemberAPI member, TransferAction action) {
        return "The Recovery Corp only sells back what it pulled from your wreck";
    }

    @Override
    public String getTooltipAppendix(CoreUIAPI ui) {
        return "Your lost cargo and ships, at their worth plus a 50% service fee.";
    }
}
