# Offline PTT

Jednoduchá Android aplikace push-to-talk pro telefony připojené ke stejné místní Wi-Fi. Internet není potřeba. Podrž tlačítko **PODRŽ PRO MLUVENÍ** a po uvolnění se přenos zastaví.

## Požadavky

- Android 8.0 (API 26) nebo novější
- Oba telefony na stejné Wi-Fi; Wi-Fi router nesmí blokovat komunikaci mezi zařízeními (například izolací klientů)
- Povolený přístup k mikrofonu

Aplikace přenáší řeč jako UDP broadcast. V této první verzi je přenos jednosměrný vždy od právě mluvícího telefonu; při souběžném mluvení se může zvuk překrývat. Aplikace funguje při otevřené obrazovce, nepokračuje jako služba na pozadí.

## Sestavení APK

Push do `main`/`master` nebo ruční spuštění workflow **Build Offline PTT APK** sestaví debug APK. Stáhneš ho v artefaktech příslušného běhu GitHub Actions.
