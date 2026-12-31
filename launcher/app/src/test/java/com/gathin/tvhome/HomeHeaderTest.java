package com.gathin.tvhome;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class HomeHeaderTest {

    @Test public void greetingStopsBeforeTheTopButtons() {
        assertEquals(1132, HomeHeader.greetingEndPadding(1696, 596, 32));
    }

    @Test public void greetingNeedsNoPaddingWithoutButtonsBesideIt() {
        assertEquals(0, HomeHeader.greetingEndPadding(1696, 1728, 32));
        assertEquals(0, HomeHeader.greetingEndPadding(1696, 1800, 32));
    }
}
