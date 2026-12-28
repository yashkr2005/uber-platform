package com.uber.auth.message;

/** One way to deliver a message, e.g. a mail server or an SMS service. */
public interface Provider {

    String name();

    /** @return true for a stand-in: whatever it takes never leaves this machine */
    default boolean staysHere() {
        return false;
    }

    /**
     * Returns when the service has taken the message.
     *
     * @param to      a phone number (E.164) or an e-mail address
     * @param subject for e-mail; ignored by SMS
     * @throws Failed with a reason that is safe in a log
     */
    void send(String to, String subject, String text) throws Failed;

    /** Has no cause on purpose: messages of mail and HTTP libraries repeat addresses, and URLs with keys in them. */
    class Failed extends Exception {
        public Failed(String reason) {
            super(reason, null, false, false);
        }
    }
}
