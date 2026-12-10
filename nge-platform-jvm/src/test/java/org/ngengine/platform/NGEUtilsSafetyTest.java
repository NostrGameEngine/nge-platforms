/**
 * BSD 3-Clause License
 * 
 * Copyright (c) 2025, Riccardo Balbo
 * 
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * 3. Neither the name of the copyright holder nor the names of its
 *    contributors may be used to endorse or promote products derived from
 *    this software without specific prior written permission.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package org.ngengine.platform;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigInteger;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.Test;

public class NGEUtilsSafetyTest {

    @Test
    public void httpOriginsIncludeSchemeHostAndEffectivePort() {
        URI origin = URI.create("https://cdn.example.test/resource");
        assertTrue(NGEUtils.isSameHttpOrigin(origin, URI.create("https://CDN.example.test:443/other")));
        assertFalse(NGEUtils.isSameHttpOrigin(origin, URI.create("https://other.example.test/other")));
        assertFalse(NGEUtils.isSameHttpOrigin(origin, URI.create("http://cdn.example.test/other")));
        assertFalse(NGEUtils.isSameHttpOrigin(origin, URI.create("https://cdn.example.test:8443/other")));
        assertFalse(NGEUtils.isSameHttpOrigin(URI.create("//cdn.example.test/resource"), origin));
    }

    @Test
    public void followsOnlySupportedHttpRedirectStatuses() {
        for (int status : new int[] { 301, 302, 303, 307, 308 }) {
            assertTrue(NGEUtils.isHttpRedirectStatus(status));
        }
        for (int status : new int[] { 200, 300, 304, 305 }) {
            assertFalse(NGEUtils.isHttpRedirectStatus(status));
        }
    }

    @Test
    public void selectsTheHttpMethodForEachRedirect() {
        assertEquals("GET", NGEUtils.getHttpMethodForRedirect("POST", 301));
        assertEquals("GET", NGEUtils.getHttpMethodForRedirect("post", 302));
        assertEquals("GET", NGEUtils.getHttpMethodForRedirect("PUT", 303));
        assertEquals("GET", NGEUtils.getHttpMethodForRedirect("GET", 303));
        assertEquals("HEAD", NGEUtils.getHttpMethodForRedirect("HEAD", 303));
        assertEquals("PUT", NGEUtils.getHttpMethodForRedirect("PUT", 302));
        assertEquals("POST", NGEUtils.getHttpMethodForRedirect("POST", 307));
        assertEquals("POST", NGEUtils.getHttpMethodForRedirect("POST", 308));
        assertEquals("POST", NGEUtils.getHttpMethodForRedirect("POST", 200));
        String extensionMethod = String.join("", "CUSTOM", "-METHOD");
        assertSame(extensionMethod, NGEUtils.getHttpMethodForRedirect(extensionMethod, 307));
    }

    @Test
    public void safeLongBigIntegerOutOfRangeThrows() {
        BigInteger tooLarge = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE);
        try {
            NGEUtils.safeLong(tooLarge);
            fail("Expected IllegalArgumentException for out-of-range BigInteger");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("out of range"));
        }
    }

    @Test
    public void safeFloatPreservesNaNAndInfinityMappings() {
        assertTrue(Float.isNaN(NGEUtils.safeFloat(Double.NaN)));
        assertEquals(Float.POSITIVE_INFINITY, NGEUtils.safeFloat(Double.POSITIVE_INFINITY), 0.0f);
        assertEquals(Float.NEGATIVE_INFINITY, NGEUtils.safeFloat(Double.NEGATIVE_INFINITY), 0.0f);
    }

    @Test
    public void safeDoublePreservesNaNAndInfinityMappings() {
        assertTrue(Double.isNaN(NGEUtils.safeDouble(Float.NaN)));
        assertEquals(Double.POSITIVE_INFINITY, NGEUtils.safeDouble(Float.POSITIVE_INFINITY), 0.0);
        assertEquals(Double.NEGATIVE_INFINITY, NGEUtils.safeDouble(Float.NEGATIVE_INFINITY), 0.0);
    }

    @Test
    public void safeFloatRejectsFiniteDoubleOverflowToInfinity() {
        try {
            NGEUtils.safeFloat(Double.MAX_VALUE);
            fail("Expected IllegalArgumentException for finite double overflowing float");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("out of range"));
        }
    }

    @Test
    public void safeByteArraySupportsDirectByteBufferWithoutArray() {
        ByteBuffer direct = ByteBuffer.allocateDirect(3);
        direct.put((byte) 1).put((byte) 2).put((byte) 3);
        direct.flip();

        byte[] out = NGEUtils.safeByteArray(direct);
        assertArrayEquals(new byte[] { 1, 2, 3 }, out);
    }

    @Test
    public void safeCollectionOfStringArraySanitizesMixedList() {
        List<Object> mixed = new ArrayList<>();
        mixed.add(new String[] { "a", null });
        mixed.add(List.of("b", 123));

        Collection<String[]> out = NGEUtils.safeCollectionOfStringArray(mixed);
        assertEquals(2, out.size());

        List<String[]> asList = new ArrayList<>(out);
        assertArrayEquals(new String[] { "a", "" }, asList.get(0));
        assertArrayEquals(new String[] { "b", "123" }, asList.get(1));
    }

    @Test
    public void safeStringArrayHandlesNullEntries() {
        String[] in = new String[] { "x", null, "y" };
        String[] out = NGEUtils.safeStringArray(in);
        assertArrayEquals(new String[] { "x", "", "y" }, out);
    }

    @Test
    public void stringMemoryLimitsPreserveBoundariesWithoutOverflow() {
        MemoryLimits limits = new MemoryLimits();
        assertTrue(limits.checkForString(0));
        assertTrue(limits.checkForString(1024 * 1024));
        assertTrue(!limits.checkForString(1024 * 1024 + 1));
        assertTrue(!limits.checkForString(-1));
        assertTrue(!limits.checkForString(Integer.MIN_VALUE));
        assertTrue(!limits.checkForString(Integer.MAX_VALUE));
    }

    @Test
    public void inheritedStringLimitRespectsCustomPolicyHook() {
        MemoryLimits limits = new MemoryLimits() {
            @Override
            protected boolean checkLimit(long size, long limit) {
                return size >= 0 && size <= 4;
            }
        };
        assertTrue(limits.checkForString(2));
        assertTrue(!limits.checkForString(3));
        assertTrue(!limits.checkForString(-1));
    }
}
