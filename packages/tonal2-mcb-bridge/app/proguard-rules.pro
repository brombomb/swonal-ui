# Keep Android manifest components and Binder bridge classes intact under R8.
-keep class com.swonal.mcbbridge.McbBridgeService { *; }
-keep class com.swonal.mcbbridge.BootReceiver { *; }
-keep class com.swonal.mcbbridge.SleepAdminReceiver { *; }
