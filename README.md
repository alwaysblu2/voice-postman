# 음성우체부 · 무료AI 아재공방

## 말로 여러 AI 앱을 오가는 음성 접근성 도구

음성우체부는 새로운 AI 챗봇이 아닙니다.

사용자가 블루투스 이어폰으로 말하면 말을 글자로 바꿔 선택한 AI 앱에 입력·전송하고, AI의 글자 답변을 다시 음성으로 들려주는 **전달 앱**입니다. 여러 AI를 각각 잘하는 일에 맞춰 사용할 수 있도록 돕는 것이 목적입니다.

[작동 영상 보기](demo.mp4)

> 음성 인식에 일부 오타가 있어도, 맥락을 아는 AI가 사용자의 뜻을 이해하는 데는 큰 무리가 없었습니다.

## 왜 만들었나

처음에는 여러 AI에게 같은 내용을 복사해서 옮기는 일이 불편했습니다.

- 사용자는 음성으로 말한다.
- 음성우체부는 말을 글자로 바꿔 선택한 AI 앱에 전달한다.
- 답변은 음성우체부가 다시 음성으로 들려준다.

복사해서 옮기던 불편에서 출발해, 음성으로 여러 AI 앱을 오가는 구조가 됐습니다.

## 사용 방법

1. 사용할 AI 앱에 먼저 로그인해 둡니다.
2. 음성우체부에서 보낼 AI 앱과 부를 이름을 정합니다.
3. 블루투스 이어폰을 연결하고 음성우체부를 켭니다.
4. 말한 뒤 마지막에 “보내줘”라고 말합니다.
5. 음성우체부가 말을 글자로 바꿔 선택한 AI 앱에 입력하고 전송합니다.
6. AI 답변이 오면 음성우체부가 음성으로 읽어줍니다.

## 접근성과 보안 원칙

- 음성우체부는 판단하거나 요약하는 AI가 아닙니다.
- 사용자가 말한 내용을 그대로 전달하고, 답변을 그대로 들려줍니다.
- 대기 중에는 음성우체부와 사용자가 지정한 AI 앱에서 접근성 이벤트를 받고, 전달·답변 대기 중에는 대상 AI 앱 하나로 범위를 좁힙니다.
- 입력창 글자 입력, 붙여넣기 대체 경로, 전송 버튼 클릭, 버튼 좌표 탭 대체 경로, 새 답변 확인, 홈 화면 복귀에 접근성을 사용합니다.
- 자동 입력 경로에서는 전달할 글이 시스템 클립보드에 복사될 수 있습니다.
- 실험용 채팅방 기능은 보낸 기록과 보고를 최대 30일 동안 앱 내부에 보관할 수 있습니다.
- 음성우체부 자체는 인터넷 권한을 요청하지 않지만, 폰의 음성 인식·TTS 제공자와 대상 AI 앱의 처리 방식은 각 제공자의 정책을 따릅니다.
- 화면을 마음대로 조작하는 앱이 아닙니다. 결제, 삭제, 설정 변경처럼 되돌리기 어려운 일은 하지 않습니다.
- 개인정보를 수집하거나 판매하기 위한 앱이 아닙니다.
- 접근성 권한 자체가 강한 권한이라, 사용하는 범위를 좁게 제한하는 것이 보안 원칙입니다.

## 현재 상태

2027년 1월 1일 첫 공개입니다. 소개와 작동 영상에 이어 ver13 소스를 공개합니다.

현재 소스는 실험·개발 중인 버전입니다. 기본 이름에 `피클`, `자기야` 같은 애칭이 들어 있는 것은 발음이 서로 헷갈리지 않게 구분하려고 넣은 실험용 기본값이며, 사용자가 설정에서 바꿀 수 있습니다.

설치 파일은 디버그 빌드와 정식 서명본을 구분해 안내한 뒤 공개합니다. 완성품이라고 말할 단계는 아니며, 답변 음성 낭독의 안정성, 잘못된 AI에게 전달되는 경우 줄이기, 긴 답변과 짧은 답변을 빠짐없이 읽기 등을 계속 고치고 있습니다.

이 저장소는 지금 어디까지 진행됐는지 알리기 위해 공개합니다. 무료 AI로 제작하다 보니 한도와 대기 때문에 진행이 많이 더딜 수 있습니다. 게임, 편의성 프로그램 등 여러 가지가 함께 진행되고 있으며, 업그레이드할 때마다 이곳에 올리겠습니다.

## 라이선스

이 프로젝트는 SpeakGPT(AndraxDev/speak-gpt, Apache License 2.0)를 바탕으로 수정·재구성했습니다.

SpeakGPT에서 온 부분과 기존 저작권 고지는 Apache License 2.0을 따르며, 음성우체부의 새 코드와 수정·결합된 배포본은 GNU General Public License v3.0으로 공개합니다. 자세한 범위는 `NOTICE`, `LICENSE`, `LICENSE-APACHE-2.0.txt`를 확인하세요.

누구나 가져다 고칠 수 있지만, 고친 버전을 나눌 때는 GPL-3.0 조건에 따라 소스도 공개하고 같은 라이선스를 붙여야 하며, Apache-2.0 부분의 저작권·라이선스 고지도 유지해야 합니다.

기획과 방향은 제작자가 정했고, 무료 AI들의 도움을 받아 만들고 있습니다.

**무료AI 아재공방**

무료로 도움받았으니, 만든 것도 무료로 나눕니다.

---

# Voice Postman · Free AI Ajae Workshop

## A voice accessibility tool for moving between AI apps

Voice Postman is not another AI chatbot. Speak through Bluetooth earphones, and the app turns your speech into text, enters and sends it in the AI app you selected, then reads the AI's text reply aloud.

[Watch the demo](demo.mp4)

While waiting, accessibility events are limited to Voice Postman and the AI apps selected by the user; during delivery and reply waiting, the scope is narrowed to the single target AI app. Accessibility is used for text entry, a paste fallback, send-button clicks, a coordinate-tap fallback, new-reply detection, and returning home. It is not made to collect or sell personal information, freely control the screen, or perform hard-to-reverse actions such as payments, deletions, or settings changes.

This first public release on January 1, 2027 contains the introduction, demo video, and ver13 source code. An installable file will follow after the debug build and properly signed release are separated and documented.

This project is modified and rebuilt from SpeakGPT (AndraxDev/speak-gpt, Apache License 2.0). Portions from SpeakGPT remain under Apache License 2.0; new Voice Postman code and the modified combined distribution are released under the GNU General Public License v3.0. See `NOTICE`, `LICENSE`, and `LICENSE-APACHE-2.0.txt`.

**Free AI Ajae Workshop**

Help received for free is shared for free.

## 한눈에 보기

| 구분 | 내용 |
| --- | --- |
| 입력 | 블루투스 이어폰 또는 폰 마이크 음성 |
| 전달 | 말을 글자로 바꿔 선택한 AI 앱에 입력·전송 |
| 출력 | AI의 글자 답변을 음성으로 재생 |
| 역할 | 판단·요약하지 않는 중간 전달자 |
| 현재 공개 | 소개글, 작동 영상, ver13 소스 |
| 다음 공개 | 정식 서명 설치 파일과 설치 화면 안내 |
| 라이선스 | 새 코드·결합 배포본 GPL-3.0, SpeakGPT 부분 Apache-2.0 |

## 작동 흐름

1. 사용자가 블루투스 이어폰으로 말한다.
2. 음성우체부가 말을 글자로 바꾼다.
3. 사용자가 정한 AI 앱을 열고 입력창에 글을 넣는다.
4. 전송 버튼을 눌러 메시지를 보낸다.
5. 새 답변을 확인해 음성으로 읽어준다.
6. 전송과 낭독이 끝나면 원래 보던 창으로 돌아가는 것을 목표로 한다.

음성 인식 글자가 조금 틀려도, 앞뒤 대화와 사용자의 말버릇을 아는 AI는 뜻을 이어서 이해할 수 있습니다. 그래서 이 앱은 글자 하나하나를 완벽하게 맞히는 것보다, **맥락을 아는 AI에게 말을 끊기지 않게 전달하는 것**을 중요하게 봅니다.

## 지금 되는 것

- 블루투스 이어폰으로 말해 글자로 전송
- 선택한 AI 앱으로 자동 입력·전송
- AI 답변을 음성으로 듣기
- 여러 AI를 역할에 따라 나눠 사용
- 말한 내용을 화면에서 확인
- 전송 뒤 원래 창으로 돌아가기

## 아직 고치는 중

- 답변 음성 낭독의 안정성
- 짧은 답변과 긴 답변을 빠짐없이 읽기
- 잘못된 AI에게 전달되는 경우 줄이기
- 수신자가 애매하면 보내지 말고 확인하기
- 음성 인식 안내음이 대화를 끊지 않게 줄이기
- 화면이 바뀌어도 원래 자리로 돌아오기
- AI 채팅방과 음성우체부를 하나의 앱으로 합치기

## 설치 파일을 공개할 때 안내할 것

설치 파일은 아직 공개하지 않았습니다. 공개할 때는 처음 사용하는 사람도 따라 할 수 있도록 실제 폰 화면 캡처를 순서대로 넣을 예정입니다.

- Play 프로텍트 경고가 나올 때 확인할 것
- 제한된 설정 허용 방법
- 접근성 켜는 방법
- 배터리 제한을 풀어 앱이 꺼지지 않게 하는 방법
- 블루투스 이어폰 연결과 음성 출력 확인 방법

## 제작 과정

처음에는 한 AI가 다른 AI들에게 메시지를 전달해주면 좋겠다고 생각했습니다. 처음 만들어진 것은 내용을 넣으면 양식을 만들어주는 자동폼에 가까웠고, 결국 복사해서 옮기는 일은 그대로 남았습니다.

그 뒤 방향을 바꿨습니다. 사용자는 음성으로 말하고, 음성우체부는 선택한 AI 앱에 글을 전달하며, 최종 답변은 다시 음성으로 들려주는 구조입니다.

기획과 방향은 제작자가 정했고, 무료 AI들의 도움을 받아 만들고 있습니다. 실패와 한도 때문에 막힌 과정도 제작 과정의 일부로 기록합니다.

제작 과정은 유튜브 채널 **무료AI 아재공방**에서 공개할 예정입니다. (커밍순)

---

## English summary

**Voice Postman** is a voice accessibility tool for moving between AI apps. It is not another AI chatbot and it does not summarize or rewrite the user's message.

1. The user speaks through Bluetooth earphones or the phone microphone.
2. Voice Postman converts the speech to text.
3. It opens the selected AI app, enters the text, and sends it.
4. It detects the new reply and reads it aloud.
5. It aims to return to the previous screen after delivery and playback.

Even when speech recognition contains small errors, an AI that knows the conversation context can often understand the intended meaning. The goal is not perfect transcription of every character, but uninterrupted delivery to an AI that understands the context.

### Current status

- Bluetooth voice input and delivery are working.
- Replies can be read aloud.
- Multiple AI apps can be assigned different roles.
- Reply playback stability, recipient confirmation, recognition prompt sounds, and returning to the previous screen are still being improved.
- This first public release contains the introduction, demo video, and ver13 source code. An installable file will follow after the debug build and properly signed release are separated and documented.

### Accessibility and safety principles

While waiting, accessibility events are limited to Voice Postman and the AI apps selected by the user; during delivery and reply waiting, the scope is narrowed to the single target AI app. Accessibility is used for text entry, a paste fallback, send-button clicks, a coordinate-tap fallback, new-reply detection, and returning home. Voice Postman is not designed to operate the whole phone, make payments, delete data, or change system settings. If the recipient is unclear, the goal is to stop and ask rather than send the message to the wrong AI.

### License

Modified and rebuilt from SpeakGPT (AndraxDev/speak-gpt, Apache License 2.0). SpeakGPT portions remain under Apache License 2.0; new Voice Postman code and the modified combined distribution are under GPL-3.0. See `NOTICE`, `LICENSE`, and `LICENSE-APACHE-2.0.txt`.

---

# 소스 안내

## 작동 방식

1. 사용자가 폰 또는 블루투스 이어폰으로 말합니다.
2. 안드로이드 음성 인식 서비스가 말을 글자로 바꿉니다.
3. 사용자가 지정한 AI 앱을 열고, 접근성 서비스가 입력창에 글을 넣고 전송 버튼을 누릅니다.
4. 새 답변을 확인해 안드로이드 TTS로 읽어줍니다.
5. 설정에 따라 원래 보던 앱이나 홈 화면으로 돌아갑니다.

음성 인식과 TTS는 폰에 설치된 안드로이드 제공 서비스를 사용합니다. 음성우체부 자체는 `INTERNET` 권한을 요청하지 않지만, 선택된 음성 인식·TTS 제공자와 대상 AI 앱의 처리 방식은 각 제공자의 정책을 따릅니다. 오프라인 인식을 강제하지 않으므로 “음성이 절대 폰 밖으로 나가지 않는다”고 보장하지 않습니다.

## 접근성 사용 범위

접근성 서비스는 사용자가 켜고 지정한 AI 앱을 대상으로 동작합니다.

- 초기 설정과 대기 중에는 음성우체부와 사용자가 지정한 AI 앱 패키지에서 이벤트를 받습니다.
- 전달·답변 대기 중에는 대상 AI 앱 하나로 범위를 좁힙니다.
- `packageNames = null`로 모든 앱을 감시하지 않습니다.
- 대상 앱의 입력창 찾기, 글자 입력, 붙여넣기 대체 경로, 전송 버튼 클릭, 버튼 좌표 탭 대체 경로, 새 답변 읽기에 사용합니다.
- 원래 화면이 홈 화면이면 홈 이동 동작을 사용할 수 있습니다.

접근성은 강한 권한입니다. 결제·삭제·시스템 설정 변경을 목적으로 만들지 않았지만, 대상 앱 화면 구조를 잘못 판단하면 의도와 다른 입력이나 클릭이 일어날 수 있으므로 중요한 작업에서는 화면을 확인해야 합니다.

## 권한

앱은 다음 권한을 선언합니다.

- `RECORD_AUDIO`: 음성 입력
- `SYSTEM_ALERT_WINDOW`: 다른 앱 위에 떠 있는 음성 창
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`: 마이크 사용 중 서비스 유지
- `POST_NOTIFICATIONS`: 실행 상태와 승인 알림
- `BLUETOOTH_CONNECT`, `MODIFY_AUDIO_SETTINGS`: 블루투스 이어폰 마이크·소리 경로
- `WAKE_LOCK`: 듣는 동안 화면·프로세스 유지
- `VIBRATE`: 상태 진동

`INTERNET`, 카메라, 위치, 연락처, 문자, 전화 권한은 선언하지 않습니다.

## 저장과 클립보드

- 지정한 AI 앱, 애칭, 음성 설정, 단어 교정 규칙은 앱 내부 저장소에 저장됩니다.
- 실험용 채팅방 기능은 보낸 기록과 보고를 최대 30일 동안 앱 내부 저장소에 보관할 수 있습니다.
- 자동 입력 경로에서는 전달할 글을 시스템 클립보드에 복사합니다. Android 13 이상에서는 민감 정보로 표시하지만, 클립보드에 남는다는 점은 사용자가 알아야 합니다.
- 공유 인텐트 방식은 클립보드에 복사하지 않습니다.
- 앱 자체 네트워크 호출 코드는 없습니다. 다만 대상 AI 앱과 음성 인식·TTS 제공자는 각자의 방식으로 통신할 수 있습니다.

## 구성

- `app`: 음성우체부 본체
- `chat-hub`: 팀장·팀원 방식의 실험용 채팅방 모듈. 현재 앱에 포함되어 있으며, 별도 `ChatDeliveryService`는 매니페스트에 등록되지 않아 독립 접근성 서비스로 켤 수 없습니다.
- 애플리케이션 ID: `com.achim.voicepost`
- 최소 지원: Android 9(API 28)
- compile/target SDK: 35
- 버전: `5.5.0-voicepost-ver13` (versionCode 10016)

## 빌드

JDK 21과 Android SDK 35가 필요합니다.

```bash
./gradlew assembleDebug
```

GitHub Actions 워크플로는 디버그 APK를 만듭니다. 디버그 APK는 개발·시험용이며 정식 배포 서명이 아닙니다.

## 라이선스와 바탕

이 프로젝트는 SpeakGPT(AndraxDev/speak-gpt)를 바탕으로 수정·재구성했습니다.

- SpeakGPT에서 온 부분과 기존 저작권 고지는 Apache License 2.0을 따릅니다. 전문은 `LICENSE-APACHE-2.0.txt`에 있습니다.
- 음성우체부의 새 코드와 수정·결합된 배포본은 GNU General Public License v3.0으로 공개합니다. 전문은 `LICENSE`에 있습니다.
- 자세한 출처와 적용 범위는 `NOTICE`를 확인하세요.

**무료AI 아재공방** — 무료로 도움받았으니, 만든 것도 무료로 나눕니다.

## 제보와 참고

버그 제보와 제안은 개인 이메일 대신 [GitHub Issues](https://github.com/alwaysblu2/voice-postman/issues)로 보내주세요. 무료 공개작은 있는 그대로 제공되며, 사용으로 생긴 결과에 대한 책임은 제한됩니다.
