package com.uber.auth.crypto;

import com.uber.common.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * E-mail addresses in one form, and their keyed hashes (see {@link PhoneNumbers}
 * for why the hash needs a key).
 *
 * <p>The address itself is only trimmed and written in lower case. What follows a
 * "+" stays: at most providers {@code asha+uber@} and {@code asha@} are one
 * mailbox, but where they are not, a mail without it goes to somebody else.
 * For counting how many mails a mailbox gets, it is left out ({@link #mailboxHash}).
 */
@Component
public class EmailAddresses {

    /** ASCII only, one address, no quotes, spaces or line breaks: nothing that can add a header or a second recipient. */
    private static final Pattern FORM = Pattern.compile(
            "[a-z0-9!#$%&'*+/=?^_`{|}~-]+(\\.[a-z0-9!#$%&'*+/=?^_`{|}~-]+)*@([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");

    private final PhoneNumbers hasher;

    public EmailAddresses(PhoneNumbers hasher) {
        this.hasher = hasher;
    }

    public static Optional<String> normalize(String input) {
        if (input == null || input.length() > 320) {
            return Optional.empty();
        }
        String address = input.strip().toLowerCase(Locale.ROOT);
        return address.length() <= 254 && address.indexOf('@') <= 64 && FORM.matcher(address).matches()
                ? Optional.of(address) : Optional.empty();
    }

    /** @throws ApiException 400 INVALID_EMAIL */
    public static String normalized(String input) {
        return normalize(input).orElseThrow(() ->
                new ApiException(HttpStatus.BAD_REQUEST, "INVALID_EMAIL", "This is not an e-mail address, e.g. asha@example.com"));
    }

    public String hash(String address) {
        return hasher.hash("email:" + address);
    }

    /** The same for asha@, asha+1@ and asha+2@: a limit per address would be no limit. */
    public String mailboxHash(String address) {
        return hasher.hash("mailbox:" + address.replaceFirst("(?<=.)\\+[^@]*@", "@"));
    }

    /** a•••@example.com, for showing it to its owner. */
    public static String masked(String address) {
        return address.charAt(0) + "•••" + address.substring(address.indexOf('@'));
    }
}
