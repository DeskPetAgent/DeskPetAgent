# Keep components referenced from AndroidManifest and JNI bindings.
-keep class com.xiaod.agent.ui.MainActivity { *; }
-keep class com.xiaod.agent.notify.TaskActionReceiver { *; }
-keep class com.xiaod.agent.service.VoiceStandbyService { *; }
-keep class com.xiaod.agent.service.AgentTaskService { *; }
-keep class com.xiaod.agent.service.ScreenVisionStreamService { *; }
-keep class com.xiaod.agent.core.cua.XiaoDAccessibilityService { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
