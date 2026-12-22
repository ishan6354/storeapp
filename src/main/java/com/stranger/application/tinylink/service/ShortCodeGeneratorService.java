package com.stranger.application.tinylink.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;

/**
 * Generates random Base62 codes for TinyLink.
 *
 * A generated code becomes the short identifier used
 * to resolve a StoreApp sharing link.
 *
 * BASE62 CHARACTER SET:
 *
 * 0-9  : 10 digits
 * A-Z  : 26 uppercase letters
 * a-z  : 26 lowercase letters
 *
 * Total: 62 characters.
 *
 * SECURITY:
 *
 * SecureRandom is used instead of Random because
 * sharing-link codes should be difficult to guess.
 *
 * CONFIGURATION:
 *
 * storeapp.tinylink.short-code-length
 *
 * Default: 10 characters.
 */
@Service
public class ShortCodeGeneratorService {

    /*
     * Every character that can appear in a generated short code.
     *
     * The database migration also restricts short codes
     * to letters and numbers, so this alphabet matches
     * the database constraint.
     */
    private static final String BASE62_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";


    /*
     * SecureRandom generates unpredictable random values.
     *
     * One generator is reused by this Spring singleton service
     * instead of creating a new generator for every request.
     */
    private final SecureRandom secureRandom;


    /*
     * Number of characters in every generated short code.
     *
     * This value comes from application configuration.
     */
    private final int codeLength;


    /**
     * Creates the short-code generator.
     *
     * @param codeLength configured length of generated codes
     */
    public ShortCodeGeneratorService(
            @Value("${storeapp.tinylink.short-code-length:10}")
            int codeLength
    ) {

        /*
         * Our database constraint allows codes between
         * 3 and 32 characters.
         *
         * Enforce the same limits here so the generator
         * never produces an invalid code.
         */
        if (codeLength < 3 || codeLength > 32) {

            throw new IllegalArgumentException(
                    "Short-code length must be between 3 and 32 characters."
            );
        }

        this.codeLength = codeLength;

        // Initialize the secure random number generator.
        this.secureRandom = new SecureRandom();
    }


    /**
     * Generates a random Base62 short code.
     *
     * GENERATION PROCESS:
     *
     * 1. Create an empty StringBuilder.
     * 2. Generate a random index between 0 and 61.
     * 3. Retrieve the character at that index.
     * 4. Append the character to the code.
     * 5. Repeat until the configured length is reached.
     *
     * @return randomly generated Base62 code
     */
    public String generate() {

        // Allocate enough space for the complete code.
        StringBuilder shortCode = new StringBuilder(codeLength);

        /*
         * Generate one random character at a time.
         *
         * nextInt(62) produces an index from 0 through 61.
         * Every character in the alphabet has an equal
         * probability of being selected.
         */
        for (int i = 0; i < codeLength; i++) {

            int randomIndex = secureRandom.nextInt(
                    BASE62_ALPHABET.length()
            );

            char randomCharacter =
                    BASE62_ALPHABET.charAt(randomIndex);

            shortCode.append(randomCharacter);
        }

        return shortCode.toString();
    }
}
