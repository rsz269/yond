# The code scanner's library creates these by name, and its own rule keeps the classes but not their constructors.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
