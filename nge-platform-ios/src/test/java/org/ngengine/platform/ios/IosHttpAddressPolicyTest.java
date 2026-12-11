package org.ngengine.platform.ios;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import org.junit.Test;

public class IosHttpAddressPolicyTest {

    @Test
    public void returnsTheValidatedAddressesToTheHttpTransport() throws Exception {
        InetAddress publicAddress = InetAddress.getByAddress(new byte[] { (byte) 192, 0, 2, 1 });
        List<InetAddress> addresses = List.of(publicAddress);
        assertEquals(addresses, IosNetworkSecurity.validateResolvedAddresses("example.test", addresses));
    }

    @Test
    public void refusesAnAddressListContainingAPrivateDestination() throws Exception {
        InetAddress publicAddress = InetAddress.getByAddress(new byte[] { (byte) 192, 0, 2, 1 });
        InetAddress privateAddress = InetAddress.getByAddress(new byte[] { 10, 0, 0, 1 });
        assertThrows(UnknownHostException.class,
            () -> IosNetworkSecurity.validateResolvedAddresses("example.test", List.of(publicAddress, privateAddress)));
    }
}
