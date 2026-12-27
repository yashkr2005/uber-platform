package com.uber.auth.message;

/**
 * One message to a person, by SMS and by e-mail.
 *
 * @param code      for the kinds that carry one
 * @param phone     where the SMS goes; null: none
 * @param email     where the e-mail goes; null: none
 * @param accountOf instead of the addresses: the phone hash of an account that may or may not
 *                  exist. The worker looks it up, so that the answer to the request, and how
 *                  long it takes, is the same either way.
 */
public record Message(Kind kind, String code, String phone, String email, String accountOf) {

    public enum Kind {
        SIGN_UP("Your verification code", "%s is your verification code. It expires in %d minutes. Never share it."),
        PASSWORD_RESET("Set a new password", "%s is the code to set a new password. It expires in %d minutes. "
                + "Did not ask for it? Then ignore this message, and never share the code."),
        ADMIN_LOGIN("Somebody is logging in to your account", "%s is your login code. It expires in %d minutes. "
                + "Your password has just been entered. If that was not you, change it now."),
        PASSWORD_CHANGED("Your password was changed", "The password of your account was changed and all other phones were logged out. "
                + "If that was not you, set a new one now with \"Forgot password\"."),
        EMAIL_CHANGED("Your e-mail address was changed", "The e-mail address of your account was changed. "
                + "If that was not you, change your password now."),
        ACCOUNT_DELETED("Your account was deleted", "Your account was deleted. Thank you for riding with us."),
        /** To our own people. No details: a mailbox is no place for them. */
        RIDE_NEEDS_HELP("A ride needs somebody to look at it", "Somebody may be in danger. Open the list of safety cases now: the urgent ones come first.");

        /** Of the e-mail. Never with the code: a locked phone shows it to everybody nearby. */
        final String subject;
        private final String text;

        Kind(String subject, String text) {
            this.subject = subject;
            this.text = text;
        }
    }

    public static Message code(Kind kind, String code, String phone, String email) {
        return new Message(kind, code, phone, email, null);
    }

    public static Message codeForAccountOf(String phoneHash, String code) {
        return new Message(Kind.PASSWORD_RESET, code, null, null, phoneHash);
    }

    public static Message notice(Kind kind, String phone, String email) {
        return new Message(kind, null, phone, email, null);
    }

    String text(long minutesLeft) {
        return code == null ? kind.text : kind.text.formatted(code, Math.max(1, minutesLeft));
    }

    /** Without the code and the addresses. */
    @Override
    public String toString() {
        return "Message{" + kind + "}";
    }
}
