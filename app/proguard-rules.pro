# Keep ML Kit GenAI Structured Output & AppFunctions annotated classes
-keep @com.google.mlkit.genai.prompt.Generable class * { *; }
-keep @androidx.appfunctions.AppFunctionSerializable class * { *; }
-keep class * extends android.app.appfunctions.AppFunctionService { *; }
-dontwarn io.ktor.**
