package dev.lowlatency.remote.control;

import dev.lowlatency.remote.common.Store;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import java.lang.reflect.Field;

/** Runs real ServicePreferences against an in-memory Android preferences/boot-count fixture. */
public final class StandbyPolicyTest {
    private static int checks;
    private static void check(boolean value,String label){
        checks++;
        if(!value)throw new AssertionError(label);
    }
    private static void process(int boot)throws Exception{
        Field field=ServicePreferences.class.getDeclaredField("cachedBoot");field.setAccessible(true);field.setInt(null,-1);
        Settings.Global.count=boot;
    }
    public static void main(String[] args)throws Exception{
        process(10);
        Context fresh=new Context();
        check(ServicePreferences.hotspotOnBoot(fresh),"hotspot defaults on under automatic boot");
        check(!ServicePreferences.auto(fresh),"new installations default off");
        ServicePreferences.runtime(fresh,true);
        check(!ServicePreferences.claimBootHotspot(fresh),"manual enable alone cannot claim hotspot");
        check(!ServicePreferences.auto(fresh),"first explicit enable preserves off");
        check(ServicePreferences.reconcile(fresh,true),"same-boot unlock preserves explicit enable");
        process(11);
        check(!ServicePreferences.reconcile(fresh,true),"next boot follows off");
        ServicePreferences.setAuto(fresh,true);
        check(!ServicePreferences.reconcile(fresh,true),"choosing next boot does not enable current boot");
        process(12);
        check(!ServicePreferences.claimBootHotspot(fresh),"boot must be reconciled first");
        check(ServicePreferences.reconcile(fresh,true),"LOCKED_BOOT_COMPLETED applies next boot intent");
        check(ServicePreferences.claimBootHotspot(fresh),"first automatic start claims hotspot");
        process(12);
        check(ServicePreferences.reconcile(fresh,true),"duplicate boot stays enabled");
        check(!ServicePreferences.claimBootHotspot(fresh),"duplicate after process restart leaves hotspot alone");
        ServicePreferences.runtime(fresh,false);
        check(ServicePreferences.auto(fresh),"manual stop preserves independent boot option");
        check(!ServicePreferences.reconcile(fresh,true),"BOOT_COMPLETED after manual stop stays stopped");
        check(!ServicePreferences.reconcile(fresh,true),"USER_UNLOCKED after manual stop stays stopped");
        process(12);
        check(!ServicePreferences.reconcile(fresh,false),"process restart after stop stays stopped");
        process(13);
        check(ServicePreferences.reconcile(fresh,true),"later real reboot enables again");
        check(ServicePreferences.claimBootHotspot(fresh),"next boot gets a new hotspot opportunity");
        ServicePreferences.setHotspotOnBoot(fresh,false);
        process(14);
        check(ServicePreferences.reconcile(fresh,true)&&!ServicePreferences.claimBootHotspot(fresh),"opt out preserves remote boot");
        ServicePreferences.setHotspotOnBoot(fresh,true);
        ServicePreferences.runtime(fresh,false);
        check(!ServicePreferences.claimBootHotspot(fresh),"manual stop blocks pending hotspot work");
        ServicePreferences.runtime(fresh,true);
        ServicePreferences.setAuto(fresh,false);
        check(ServicePreferences.reconcile(fresh,false),"disabling future boot does not interrupt active runtime");
        process(15);
        check(!ServicePreferences.reconcile(fresh,true),"later real boot honors changed preference");

        Context oldOn=new Context();
        Store.prefs(oldOn).edit().putBoolean("enabled",true).commit();
        check(ServicePreferences.auto(oldOn),"upgrade from enabled retains boot intent");
        ServicePreferences.runtime(oldOn,false);
        check(ServicePreferences.auto(oldOn),"migration freezes before first new stop");
        Context oldOff=new Context();
        Store.prefs(oldOff).edit().putBoolean("enabled",false).commit();
        ServicePreferences.runtime(oldOff,true);
        check(!ServicePreferences.auto(oldOff),"upgrade from disabled keeps boot off after AIDL start");

        Context reopen=new Context();
        process(20);
        check(!ServicePreferences.shouldRestore(reopen,true),"first launch waits for owner consent");
        check(!ServicePreferences.shouldRestore(reopen,false),"fresh install cannot resume on upgrade");
        ServicePreferences.runtime(reopen,true);
        process(20);
        check(ServicePreferences.shouldRestore(reopen,true),"reopen enabled app after process exit");
        check(ServicePreferences.shouldRestore(reopen,false),"replace a previously running package");
        process(21);
        check(!ServicePreferences.reconcile(reopen,true),"boot switch off leaves service stopped at boot");
        check(!ServicePreferences.shouldRestore(reopen,false),"package update cannot consume foreground-only intent");
        check(ServicePreferences.shouldRestore(reopen,true),"opening configured app after reboot restores owner's intent");
        check(!Store.prefs(reopen).getBoolean("enabled",true),"checking intent does not start a service");
        ServicePreferences.runtime(reopen,true);
        check(ServicePreferences.shouldRestore(reopen,true),"repeated entry preserves requested state");
        ServicePreferences.runtime(reopen,false);
        check(!ServicePreferences.shouldRestore(reopen,true),"opening app after explicit stop or revoke stays stopped");
        check(!ServicePreferences.shouldRestore(reopen,false),"updating after explicit stop leaves service stopped");
        Context previousVersion=new Context();
        Store.prefs(previousVersion).edit().putInt(ServicePreferences.BOOT,20)
            .putBoolean(ServicePreferences.AUTO,false).putBoolean("enabled",true).commit();
        check(!ServicePreferences.shouldRestore(previousVersion,false),"legacy enabled and boot off stays stopped on new boot");
        check(ServicePreferences.shouldRestore(previousVersion,true),"legacy intent migrates before boot state is cleared");
        Context previouslyStopped=new Context();
        Store.prefs(previouslyStopped).edit().putInt(ServicePreferences.BOOT,21)
            .putBoolean(ServicePreferences.AUTO,true).putBoolean("enabled",false).commit();
        check(!ServicePreferences.shouldRestore(previouslyStopped,true),"legacy stopped install remains stopped on open");
        check(!ServicePreferences.shouldRestore(previouslyStopped,false),"legacy stopped install remains stopped on update");
        ServicePreferences.runtime(previousVersion,false,true);
        check(ServicePreferences.shouldRestore(previousVersion,true),"failed foreground restoration retains permission to retry");
        check(!ServicePreferences.shouldRestore(previousVersion,false),"failed foreground restoration does not silently enable upgrade restoration");

        process(-1);
        ServicePreferences.runtime(oldOn,false);
        check(!ServicePreferences.reconcile(oldOn,true),"unknown epoch cannot resurrect a stopped service");
        ServicePreferences.runtime(oldOn,true);
        check(!ServicePreferences.claimBootHotspot(oldOn),"unknown epoch cannot claim hotspot");
        check(ServicePreferences.reconcile(oldOn,false),"explicit legal start does not need boot count");

        check(!BootPolicy.protectsOwner(false,false,false),"ordinary pages allow a paired session");
        check(BootPolicy.protectsOwner(true,false,false),"owner confirmation stays local");
        check(BootPolicy.protectsOwner(false,true,false),"external permission prompt stays local");
        check(BootPolicy.protectsOwner(false,false,true),"rotation gap is protected");
        int[] expected={1,2,4,8,16,32,45,45,45};
        for(int i=0;i<expected.length;i++)check(BootPolicy.backoffSeconds(i)==expected[i],"bounded retry "+i);
        System.out.println(checks+" standby policy assertions passed");
    }
}
