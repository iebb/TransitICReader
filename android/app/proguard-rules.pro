# CardBal's R8 rules, on top of proguard-android-optimize.txt and the consumer rules that
# AndroidX, Compose, kotlinx.serialization, kotlinx-datetime, MapLibre and Firebase ship.
#
# Nothing in the app is found by reflection: saved cards, backups and network bodies are
# kotlinx.serialization JSON (compile-time serializers; JSON keys come from property names
# that the plugin writes as strings, not from class or field names at run time), enums are
# stored by their constant names (kept by Enum.name()), and no class name is persisted.
# So the rules below only keep stack traces and the scan log readable.

# Crash stack traces (Play Console, AirFeedback crash reports) keep line numbers; every file
# is named "SourceFile", and mapping.txt turns frames back into class, method and line.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# The scan log (Settings › Debug Log, pasted into feedback) names each card reader by its
# class: "JapaneseICDecoder: read Suica", "Not for this tag: CEPASDecoder, ...". Keep only
# those class names (about a dozen); their code is still shrunk and optimized.
-keepnames class * implements ad.neko.cardbal.android.nfc.TransitCardDecoder
