package com.makitian.screenlink;

interface IPads {
    // Shizuku calls this fixed number to shut the helper down.
    void destroy() = 16777114;
    /** Returns an error message, or null when the gamepad exists. */
    String open(int slot, String name) = 1;
    oneway void report(int slot, in byte[] report) = 2;
    void close(int slot) = 3;
}
