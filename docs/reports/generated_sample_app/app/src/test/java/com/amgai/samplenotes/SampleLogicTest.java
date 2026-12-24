package com.amgai.samplenotes;
import org.junit.Test;
import static org.junit.Assert.*;

public class SampleLogicTest {
    @Test public void projectSanityCheck() {
        String name = "AmgaiSampleNotes";
        assertTrue(name.length() > 0);
    }
}
