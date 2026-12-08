package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * Adds public keys a repository trusts for the verification of signatures.<br>
 *
 * @param key An armored OpenPGP public key or keyring (Maven, PyPI), PEM public keys of cosign or PEM certificates of Notation (OCI), several keys may be given at once
 */
public record TrustedKeyRequest(@Nullable String key) {}
