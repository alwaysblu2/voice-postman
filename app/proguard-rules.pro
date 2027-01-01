# 음성우체부 (VoicePost) ProGuard/R8 rules
# 화면(Activity)과 접근성 서비스(Service)는 AndroidManifest 에 선언되어 있어
# AAPT 가 생성하는 규칙으로 자동 유지됩니다. 여기에는 디버그 정보만 남깁니다.

-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable,InnerClasses
