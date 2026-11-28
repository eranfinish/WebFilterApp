# A0-26 progress log (no names or emails in this file)

Device: emulator-5580, Medium_Phone_API_37.0, Android 17 (API 37, build CE2A.260420.051.A2). Started with -wipe-data,
-gpu swiftshader_indirect, -no-snapshot, 3072 MB, port 5580.

- 00-baseline.txt: clean after wipe (no owners, user 0 only, 0 accounts, device_provisioned=1, private_dns_mode null).
- Build: Gradle fails on this host ("Unable to establish loopback connection", Gradle enumerates IPv6 link-local
  addresses with a %scope that Windows rejects). Built with scripts/build26.sh (kotlinc 2.0.21 from the Gradle cache,
  d8, aapt2, apksigner from build-tools 36.0.0). Unit tests: 38/38 (build-manual-2.log).
- 01: set-device-owner succeeded on the second try (first try said "already some accounts"; the account list was empty).
- 02: createAndManageUser from the DO -> UserHandle{10}, PO = a026 DPC. Probe installed in user 10 (install-existing).
- 03: DISALLOW_CONFIG_PRIVATE_DNS added from the DO (readback true). Baseline Private DNS before any DO change: mode null
  (dumpsys: default OPPORTUNISTIC, see 02 status line).
- Finding: a probe app in the BACKGROUND has its network blocked (dumpsys connectivity: BLOCKED <uid> ... reason 40);
  every lookup fails in 2-4 ms. Fixed by starting WebProbeActivity (foreground) before each probe phase (run26.sh fg()).
- Finding: `dumpsys dnsresolver` -> "Can't find service: dnsresolver" on this image. Per-network private DNS state is
  taken from `dumpsys connectivity` (LinkProperties: UsePrivateDns, PrivateDnsServerName, ValidatedPrivateDnsAddresses).
- Chrome in user 10: not run (first-run terms screen; not bypassed). Not verified.

## Final state (end of run)
- Valid results: evidence/cells/C1..C8 (each with its own gate; C5 and C7 were re-run alone after a parent failure in their first isolated run). Summary in REPORT.md section 2.
- Invalid or tainted, kept for the record: evidence/cells-run2-tainted-after-C4 (gate added after the parent broke after C4). Invalid isolated C1 (set-up broadcasts returned nothing after cold boot) was replaced.
- Not verified: Chrome (first-run terms not bypassed), real device, API 31, dumpsys dnsresolver (service not found), parent failure cause in the first isolated runs, the child lookup path in C4.
- Emulator shut down at the end of the run.
