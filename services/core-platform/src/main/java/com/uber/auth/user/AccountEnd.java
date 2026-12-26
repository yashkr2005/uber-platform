package com.uber.auth.user;

/**
 * For the parts of the app that hold something of an account: what has to happen there when
 * its owner deletes it. So accounts do not have to know trips and drivers.
 */
public interface AccountEnd {

    /** In the transaction that deletes the account; throws an ApiException if that must not happen now. */
    void accountEnds(UserEntity user);

    /** After it. Must not fail. */
    default void accountEnded(UserEntity user) {
    }
}
