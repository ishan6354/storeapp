package com.stranger.application.tinylink;

import com.stranger.application.tinylink.service.ShortCodeGeneratorService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ShortCodeGeneratorServiceTest {

    private static final String BASE62 =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";


    @Test
    void shouldGenerateCodeWithConfiguredLength() {

        ShortCodeGeneratorService generator =
                new ShortCodeGeneratorService(10);

        String code = generator.generate();

        assertEquals(10, code.length());
    }


    @Test
    void shouldGenerateOnlyBase62Characters() {

        ShortCodeGeneratorService generator =
                new ShortCodeGeneratorService(10);

        String code = generator.generate();

        // Every generated character must belong to the Base62 alphabet.
        assertTrue(
                code.chars().allMatch(character ->
                        BASE62.indexOf(character) >= 0
                )
        );
    }


    @Test
    void shouldSupportDifferentConfiguredLengths() {

        ShortCodeGeneratorService generator =
                new ShortCodeGeneratorService(12);

        assertEquals(12, generator.generate().length());
    }


    @Test
    void shouldRejectCodeLengthBelowMinimum() {

        assertThrows(
                IllegalArgumentException.class,
                () -> new ShortCodeGeneratorService(2)
        );
    }


    @Test
    void shouldRejectCodeLengthAboveMaximum() {

        assertThrows(
                IllegalArgumentException.class,
                () -> new ShortCodeGeneratorService(33)
        );
    }
}