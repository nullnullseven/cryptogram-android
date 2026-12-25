package org.cryptogram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

/**
 * A short memo: what Telegram and the network see, what the lock hides and what it does not. Only text and links.
 * Facts about Telegram come from its own privacy policy; the rest names its source. Never opens under the spare passcode.
 */
public class Memo extends UniversalFragment {

    private static final int POLICY = 1, SERVER = 2, SYMBOLIC = 3, RYS = 4, OLD_BUG = 5, GREEN = 6, ATTACKS = 7, WHONIX = 8;
    private static final String ANALYSIS = "https://github.com/nullnullseven/telegram-mtproto-server-analysis/blob/main/";

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        View view = super.createView(context);
        listView.setSections();
        return view;
    }

    @Override
    protected CharSequence getTitle() {
        return "Что видно снаружи";
    }

    private void section(ArrayList<UItem> items, String title, String text) {
        final TextView view = new TextView(getContext());
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        view.setLineSpacing(dp(3), 1f);
        view.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        view.setPadding(dp(21), dp(4), dp(21), dp(16));
        view.setText(text);
        items.add(UItem.asHeader(title));
        items.add(UItem.asCustom(view));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        section(items, "Обычные чаты, группы и каналы",
                "Они хранятся на серверах Telegram. Telegram шифрует только транспортный уровень облачных чатов, но на сервере расшифровывает сообщения (сервер хранит ключи всех облачных чатов) и видит их открытым текстом. "
                + "По его же правилам сообщения могут проверяться автоматически, чтобы ловить спам.");
        section(items, "Чаты с замком",
                "Текст и файлы, отправленные с включённым замком, шифруются на вашем телефоне. Ключи есть только у участников, Telegram видит шифротекст.");
        section(items, "Чего замок не скрывает",
                "• с кем, когда и как часто вы переписываетесь;\n"
                + "• размер сообщений и файлов;\n"
                + "• реакции, название и участников группы;\n"
                + "• ваш номер телефона, IP-адрес и устройство.\n\n"
                + "Незнакомому собеседнику Telegram может сам показать страну вашего номера, месяц регистрации и общие группы.\n\n"
                + "По правилам Telegram IP-адрес и данные об устройствах могут храниться до 12 месяцев, а номер телефона и IP-адрес могут быть переданы властям по решению суда.");
        section(items, "Удалённые сообщения",
                "Telegram обещает стирать то, что удалено у всех, но проверить это снаружи нельзя: код его сервера закрыт. Сообщения могут быть помечены удалёнными и просто пропасть из интерфейса клиентов. "
                + "Надёжнее считать, что отправленное без замка может остаться на сервере даже после удаления в приложении.");
        section(items, "Самописный протокол",
                "Telegram использует собственный протокол MTProto. Некоторые специалисты по криптографии называют его странным и нестандартным. "
                + "В первой версии протокола была обнаружена серьёзная ошибка: сервер мог незаметно расшифровать переписку секретного чата, и сверка ключей этого не показывала. "
                + "Её давно исправили. Доказательств умысла нет, но этот случай показывает, почему шифрование лучше не изобретать самому, а брать то, что годами проверяли независимые специалисты.\n\n"
                + "Поэтому зашифрованный чат в Cryptogram построен на открытой библиотеке Signal.");
        section(items, "Что видит провайдер или владелец Wi-Fi",
                "Сообщений он не видит. Но в трафике Telegram есть номер ключа, и по нему можно узнать ваш телефон, даже если вы перешли в другую сеть. "
                + "Это особенность самого Telegram, приложение её не исправит.");
        section(items, "Что помогает",
                "• Для личных сообщений включайте замок и сверяйте код с собеседником.\n"
                + "• Поставьте облачный пароль: без него в аккаунт можно войти по одному коду из СМС.\n"
                + "• Не переходите по подозрительным ссылкам, даже если их прислал знакомый: так можно потерять аккаунт и данные на телефоне. "
                + "Не вводите код входа и облачный пароль на незнакомых сайтах.\n"
                + "• Держите включённым надёжный VPN. Он скроет номер ключа от провайдера, но не от самого VPN-сервиса.\n"
                + "• Берегите телефон: на нём переписка уже расшифрована.");

        items.add(UItem.asHeader("Подробнее"));
        items.add(UItem.asButton(POLICY, "Правила Telegram о данных", "англ."));
        items.add(UItem.asButton(SERVER, "Что может хранить сервер", russian() ? "рус." : "англ."));
        items.add(UItem.asButton(GREEN, "Криптограф Мэтью Грин о Telegram", "англ."));
        items.add(UItem.asButton(ATTACKS, "Слабые места, найденные в 2021", "англ."));
        items.add(UItem.asButton(OLD_BUG, "Старая ошибка в секретных чатах", "англ."));
        items.add(UItem.asButton(SYMBOLIC, "Слежка по трафику: Symbolic", "англ."));
        items.add(UItem.asButton(RYS, "Слежка по трафику: rys.io", "англ."));
        items.add(UItem.asButton(WHONIX, "Whonix: недостатки Telegram", "англ."));
        items.add(UItem.asShadow("«Что может хранить сервер» — опыт с независимым сервером gramsrv, который повторяет Telegram. "
                + "Он показывает, что сервер способен видеть и хранить, но не доказывает, что настоящий сервер Telegram делает так же."));
    }

    private static boolean russian() {
        return "ru".equals(LocaleController.getInstance().getCurrentLocale().getLanguage());
    }

    private static String link(int id) {
        switch (id) {
            case POLICY: return "https://telegram.org/privacy";
            case SERVER: return ANALYSIS + (russian() ? "mtproto-telegram-ru.md" : "mtproto-telegram.md");
            case SYMBOLIC: return "https://symbolic.software/blog/2026-05-21-telegram-mtproto-review/";
            case OLD_BUG: return "https://words.filippo.io/telegram-ecdh/";
            case GREEN: return "https://blog.cryptographyengineering.com/2024/08/25/telegram-is-not-really-an-encrypted-messaging-app/";
            case ATTACKS: return "https://mtpsym.github.io/"; // the authors' own page: plain words and the paper (IEEE S&P 2022)
            case WHONIX: return "https://www.whonix.org/wiki/Telegram";
            case RYS: return "https://rys.io/en/179.html";
            default: return null;
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        final String link = link(item.id);
        if (link != null) {
            Links.allow(link); // the button says where it leads
            Browser.openUrl(getContext(), link);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
