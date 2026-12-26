package port.launcher;

import android.content.Context;
import java.util.Locale;

/** The Steam card's words, in the languages and the column order of Texts. */
final class SteamTexts {
    static final int TITLE = 0, PITCH = 1, WHY = 2, SIGN_IN = 3, UNOFFICIAL = 4, SIGNED_IN = 5, SIGNED_IN_UNNAMED = 6, OWNED = 7,
        NOT_OWNED = 8, UNREACHABLE = 9, ENDED = 10, ENDED_WHY = 11, ASKING = 12, SIGN_OUT = 13, OTHER_ACCOUNT = 14,
        DIALOG = 15, STEP_OPEN = 16, STEP_SCAN = 17, CODE_NOTE = 18, OPEN_APP = 19, GETTING_CODE = 20,
        NOT_APPROVED = 21, NEW_CODE = 22, NO_CONNECTION = 23, SIGN_OUT_ASK = 24, SIGN_OUT_WHY = 25, NOT_KEPT = 26, QR = 27;
    static final int LAST = QR;

    static final String[][] TEXTS = {
        {"Steam Cloud", "Steam Cloud", "Steam Cloud", "Steam Cloud"},
        {"Continue your saves between PC and phone.", "Продолжайте свои сохранения на ПК и телефоне.",
            "Spielstände auf PC und Smartphone fortsetzen.", "Kontynuuj zapisy gry na PC i telefonie."},
        {"Optional. You sign in by QR code in the Steam app; the launcher never asks for your password.",
            "Необязательно. Вход выполняется по QR-коду в приложении Steam; лаунчер никогда не спрашивает пароль.",
            "Optional. Die Anmeldung läuft per QR-Code in der Steam-App; der Launcher fragt nie nach deinem Passwort.",
            "Opcjonalne. Logujesz się kodem QR w aplikacji Steam; launcher nigdy nie pyta o hasło."},
        {"Sign in to Steam…", "Войти в Steam…", "Bei Steam anmelden…", "Zaloguj się do Steam…"},
        {"Not affiliated with Valve.", "Не связано с Valve.", "Inoffiziell, nicht von Valve.", "Nieoficjalne, niezwiązane z Valve."},
        {"Signed in as %s", "Вход выполнен: %s", "Angemeldet als %s", "Zalogowano jako %s"},
        {"Signed in to Steam", "Вход в Steam выполнен", "Bei Steam angemeldet", "Zalogowano do Steam"},
        {"This account owns the game. Syncing saves is not part of this version yet.",
            "Игра есть на этом аккаунте. Синхронизации сохранений в этой версии ещё нет.",
            "Dieses Konto besitzt das Spiel. Das Abgleichen der Spielstände ist in dieser Version noch nicht enthalten.",
            "To konto ma tę grę. Synchronizacji zapisów nie ma jeszcze w tej wersji."},
        {"This Steam account does not own the game, so Steam Cloud is not available. The saves on this device stay as they are, and you can still play.",
            "На этом аккаунте Steam нет игры, поэтому Steam Cloud недоступен. Сохранения на устройстве не изменятся, играть по-прежнему можно.",
            "Dieses Steam-Konto besitzt das Spiel nicht, daher ist die Steam Cloud nicht verfügbar. Die Spielstände auf diesem Gerät bleiben, wie sie sind, und du kannst weiter spielen.",
            "To konto Steam nie ma tej gry, więc Steam Cloud jest niedostępne. Zapisy na tym urządzeniu pozostaną bez zmian i nadal możesz grać."},
        {"Steam could not be reached. You can still play.", "Не удалось связаться со Steam. Играть по-прежнему можно.",
            "Steam ist nicht erreichbar. Du kannst trotzdem spielen.", "Nie udało się połączyć ze Steam. Nadal możesz grać."},
        {"Steam ended this sign-in", "Этот вход в Steam завершён", "Diese Steam-Anmeldung ist beendet", "To logowanie do Steam wygasło"},
        {"Sign in again to use Steam Cloud. Your saves are not changed.", "Войдите снова, чтобы пользоваться Steam Cloud. Сохранения не изменены.",
            "Melde dich erneut an, um die Steam Cloud zu nutzen. Deine Spielstände sind unverändert.",
            "Zaloguj się ponownie, aby korzystać ze Steam Cloud. Zapisy nie zostały zmienione."},
        {"Asking Steam…", "Запрос к Steam…", "Steam wird abgefragt…", "Łączenie ze Steam…"},
        {"Sign out", "Выйти", "Abmelden", "Wyloguj się"},
        {"Other account…", "Другой аккаунт…", "Anderes Konto…", "Inne konto…"},
        {"Sign in to Steam", "Вход в Steam", "Bei Steam anmelden", "Logowanie do Steam"},
        {"1. Open the Steam app on another phone or tablet and go to Steam Guard.",
            "1. Откройте приложение Steam на другом телефоне или планшете и перейдите в Steam Guard.",
            "1. Öffne die Steam-App auf einem anderen Smartphone oder Tablet und gehe zu Steam Guard.",
            "1. Otwórz aplikację Steam na innym telefonie lub tablecie i przejdź do Steam Guard."},
        {"2. Scan this code and approve the sign-in.", "2. Отсканируйте этот код и подтвердите вход.",
            "2. Scanne diesen Code und bestätige die Anmeldung.", "2. Zeskanuj ten kod i zatwierdź logowanie."},
        {"The code renews itself. The sign-in is kept encrypted on this device until you sign out.",
            "Код обновляется сам. Вход хранится на этом устройстве в зашифрованном виде, пока вы не выйдете.",
            "Der Code erneuert sich von selbst. Die Anmeldung bleibt verschlüsselt auf diesem Gerät, bis du dich abmeldest.",
            "Kod odnawia się sam. Dane logowania są przechowywane na tym urządzeniu w postaci zaszyfrowanej, dopóki się nie wylogujesz."},
        {"Open Steam app", "Открыть Steam", "Steam-App öffnen", "Otwórz Steam"},
        {"Getting a code from Steam…", "Получение кода от Steam…", "Code wird von Steam geholt…", "Pobieranie kodu ze Steam…"},
        {"The sign-in was not approved in time.", "Вход не подтвердили вовремя.", "Die Anmeldung wurde nicht rechtzeitig bestätigt.",
            "Logowanie nie zostało zatwierdzone na czas."},
        {"New code", "Новый код", "Neuer Code", "Nowy kod"},
        {"Steam could not be reached. Check the internet connection.", "Не удалось связаться со Steam. Проверьте подключение к интернету.",
            "Steam ist nicht erreichbar. Prüfe die Internetverbindung.", "Nie udało się połączyć ze Steam. Sprawdź połączenie z internetem."},
        {"Sign out of Steam?", "Выйти из Steam?", "Von Steam abmelden?", "Wylogować się ze Steam?"},
        {"The sign-in is deleted from this device. Your saves stay on this device and in Steam Cloud.",
            "Вход будет удалён с этого устройства. Сохранения останутся на устройстве и в Steam Cloud.",
            "Die Anmeldung wird von diesem Gerät gelöscht. Deine Spielstände bleiben auf diesem Gerät und in der Steam Cloud.",
            "Dane logowania zostaną usunięte z tego urządzenia. Zapisy pozostaną na urządzeniu i w Steam Cloud."},
        {"The sign-in could not be stored on this device.", "Не удалось сохранить вход на этом устройстве.",
            "Die Anmeldung konnte auf diesem Gerät nicht gespeichert werden.", "Nie udało się zapisać danych logowania na tym urządzeniu."},
        {"QR code for the Steam app", "QR-код для приложения Steam", "QR-Code für die Steam-App", "Kod QR dla aplikacji Steam"},
    };

    private SteamTexts() { }

    static String t(Context context, int id) { return TEXTS[id][Texts.column(context)]; }
    static String fmt(Context context, int id, Object... args) { return String.format(Locale.getDefault(), t(context, id), args); }
}
