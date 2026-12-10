package dev.lowlatency.remote;

/** Pure policy. A boot identity is shared by locked-boot, boot-completed and user-unlocked. */
final class BootPolicy {
    static final int UNKNOWN=-1;
    static boolean migratedAutoStart(boolean persistedOption,boolean optionValue,boolean explicitlyEnabled){
        return persistedOption?optionValue:explicitlyEnabled;
    }
    static boolean runAfterBroadcast(boolean enabled,boolean autoStart,int recordedBoot,int thisBoot){
        // Without an OS boot identity a duplicate unlock must never undo an explicit stop.
        return thisBoot!=UNKNOWN&&(recordedBoot==thisBoot?enabled:autoStart);
    }
    static int backoffSeconds(int failures){
        return failures>=6?45:1<<Math.max(0,failures);
    }
    static boolean protectsOwner(boolean externalPrompt,boolean rotation,boolean editorVisible,boolean editorAsleep){
        return externalPrompt||rotation||editorVisible||editorAsleep;
    }
    private BootPolicy(){}
}
