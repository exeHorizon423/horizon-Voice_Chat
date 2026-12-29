package dev.horizonvoice.core;

/** Checks a Google sign-in token sent by the phone and says which account it belongs to. */
public interface TokenVerifier {
    /** The verified account. {@code uid} never changes for one Google account; {@code email} may be empty. */
    record Identity(String uid, String email) {}

    /** Thrown when a token is not valid (bad signature, expired, wrong project...). */
    final class InvalidTokenException extends Exception {
        public InvalidTokenException(String why) {
            super(why);
        }
    }

    Identity verify(String idToken) throws InvalidTokenException;
}
