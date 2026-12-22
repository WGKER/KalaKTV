package com.local.ktv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRemoteServerTest {
    @Test fun `只认局域网 IP 字面量，不解析域名`() {
        for (ok in listOf("192.168.1.20", "10.0.2.15", "172.16.0.1", "127.0.0.1", "169.254.1.1", "100.64.0.1")) assertTrue(ok, LocalRemoteServer.isPrivateIpv4(ok))
        // localhost 走系统解析一定是内网地址，用它代表被重绑定到内网的域名。
        for (bad in listOf("localhost", "evil.example", "8.8.8.8", "192.168.1", "192.168.1.256", "0300.0250.1.1", "3232235777", "192.168.1.1.evil.example", "", null))
            assertFalse("$bad", LocalRemoteServer.isPrivateIpv4(bad))
        assertTrue(LocalRemoteServer.isLanHost("localhost"))
        assertFalse(LocalRemoteServer.isLanHost("evil.example"))
    }
}
