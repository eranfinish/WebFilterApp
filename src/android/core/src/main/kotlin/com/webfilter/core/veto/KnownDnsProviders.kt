package com.webfilter.core.veto

/**
 * Hostnames of well-known public DNS-over-HTTPS and DNS-over-TLS providers, the product's built-in list (A0.27: an app that
 * talks DoH to such a server bypasses the family DNS). A name matches its subdomains too. Compiled from the providers' public
 * documentation, not verified against the live services here, and certainly not complete: a provider missing from it is
 * reached by name (it is not vetoed) or by IP address (the no-name policy decides).
 *
 * The device's own DNS host (`family.cloudflare-dns.com`) is a subdomain of an entry below and is exempted by
 * [HostVetoOptions.deviceDnsHost], which always wins.
 */
object KnownDnsProviders {
    val HOSTS: Set<String> = linkedSetOf(
        // Google
        "dns.google", "dns.google.com",
        // Cloudflare (also the device's own family DNS, exempted by the option)
        "cloudflare-dns.com", "one.one.one.one",
        // Quad9
        "dns.quad9.net", "dns9.quad9.net", "dns10.quad9.net", "dns11.quad9.net", "dns12.quad9.net",
        // AdGuard
        "dns.adguard.com", "dns.adguard-dns.com", "dns-family.adguard.com", "dns-unfiltered.adguard.com",
        "family.adguard-dns.com", "unfiltered.adguard-dns.com",
        // OpenDNS
        "doh.opendns.com", "dns.opendns.com", "doh.familyshield.opendns.com", "doh.sandbox.opendns.com",
        // NextDNS, CleanBrowsing, Mullvad, Control D, DNS.SB, DNS0.eu
        "dns.nextdns.io", "doh.cleanbrowsing.org", "dns.cleanbrowsing.org", "dns.mullvad.net", "doh.mullvad.net",
        "dns.controld.com", "freedns.controld.com", "dns.controld.dev", "doh.dns.sb", "dns0.eu",
        // Others
        "dns.alidns.com", "doh.pub", "dot.pub", "dns.twnic.tw", "doh.libredns.gr", "dns.switch.ch", "doh.applied-privacy.net",
        "dot1.applied-privacy.net", "dns.digitale-gesellschaft.ch", "doh.ffmuc.net", "public.dns.iij.jp", "odvr.nic.cz",
        "dns.rubyfish.cn", "doh.360.cn", "dns.bebasid.com",
    )
}
