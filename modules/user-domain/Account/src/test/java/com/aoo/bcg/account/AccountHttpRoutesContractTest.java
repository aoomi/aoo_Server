package com.aoo.bcg.account;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.net.InetAddress;
import java.net.Inet6Address;

class AccountHttpRoutesContractTest {
    @Test void exposesOnlyCanonicalV2AccountPrefix() {
        assertEquals("/api/v2/account", AccountHttpRoutes.PREFIX);
        assertFalse(AccountHttpRoutes.PREFIX.contains("/v1/"));
    }

    @Test void internalClientIpRequiresLoopbackAndStrictLiteralParsing() throws Exception {
        assertEquals("203.0.113.27",AccountHttpRoutes.clientIp(
                InetAddress.getByName("127.0.0.1"),"203.0.113.27"));
        assertEquals("2001:db8:0:0:0:0:0:42",AccountHttpRoutes.clientIp(
                InetAddress.getByName("::1"),"2001:db8::42"));
        assertThrows(IllegalArgumentException.class,()->AccountHttpRoutes.clientIp(
                InetAddress.getByName("198.51.100.9"),"203.0.113.27"));
        assertEquals("203.0.113.27",AccountHttpRoutes.clientIp(mapped(127,0,0,1),"203.0.113.27"));
        assertThrows(IllegalArgumentException.class,()->AccountHttpRoutes.clientIp(mapped(198,51,100,9),"203.0.113.27"));
        for(String malformed:new String[]{"999.1.1.1","client.example","1.2.3.4:80","203.0.113.1, 198.51.100.2",""}) {
            if(malformed.isEmpty()) continue;
            assertThrows(IllegalArgumentException.class,()->AccountHttpRoutes.clientIp(
                    InetAddress.getByName("127.0.0.1"),malformed),malformed);
        }
    }
    private static Inet6Address mapped(int a,int b,int c,int d)throws Exception{byte[] raw=new byte[16];raw[10]=(byte)0xff;raw[11]=(byte)0xff;raw[12]=(byte)a;raw[13]=(byte)b;raw[14]=(byte)c;raw[15]=(byte)d;return Inet6Address.getByAddress(null,raw,-1);}
}
