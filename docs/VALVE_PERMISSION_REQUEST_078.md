# Draft — Permission inquiry to Valve / Steamworks

**Status: NOT SENT.** Review and submit manually through an appropriate
official Steamworks support route:
https://partner.steamgames.com/doc/help/contact

Do not send Steam account passwords, refresh tokens, Steam Guard QR values,
private user IDs or access keys with the request.

**Subject:** Request for written guidance on an independent Android client
using Steam CM, PICS and authorized depot downloads

Hello Valve / Steamworks Support,

I develop AndroidPC, an independent Android application that provides a
Windows compatibility environment using Wine and Box64. We are evaluating
an optional feature called Steam Lite and want to determine whether it
can be offered in a public Android distribution.

**Architecture under review:**
- The Android user opts in and approves Steam Guard QR authentication.
- The client uses third-party Rust libraries `steam_cm_protocol` and
  `steamroom_client` to establish Steam CM sessions.
- It can query PICS metadata for games in the authenticated user's library.
- It requests authorization for specific Steam depots and, when permitted by
  Steam, retrieves game content from Steam CDN to the user's app-private
  device storage, verifying files using manifest hashes and lengths.
- It does not upload or redistribute Steam games through a developer-owned
  content distribution service and does not intentionally bypass DRM.
- Games are launched locally through the user's Wine/Box64 runtime.
- A refresh token can be saved encrypted locally through Android Keystore;
  the user can delete the saved session.
- AndroidPC is independent from Valve; it does not claim sponsorship or
  official Steam client status. The public application may contain ads
  through Google Mobile Ads.

**Questions requesting written clarification:**
1. Is this implementation allowed under the Steam Subscriber Agreement,
   especially Section 2.G regarding protocol emulation or redirection,
   if the user authenticates with Steam Guard and Steam confirms depot
   access? If not, is there an authorization procedure or an officially
   supported alternative API/SDK?
2. Does Valve require prior written consent for offering this capability
   in a third-party Android app on Google Play, including an app with ads?
3. Are there required limitations on Steam CM/PICS/CDN communication,
   session handling, anti-abuse controls, game content or telemetry?
4. What written conditions apply to descriptive references to Steam,
   disclaimers, and any use of Steam artwork in an independent app?
5. If the feature may not be distributed in this form, which approach
   would Valve recommend for users to access their legally licensed
   Windows game content from an Android compatibility environment?

We are withholding public deployment of the nonofficial Steam Lite
feature pending clarification. We appreciate specific links to the
relevant terms, licensing process or required agreements.

Thank you.

AndroidPC development
GitHub: https://github.com/HarveyYasuo/AndroidPC
Public policy: https://harveyyasuo.github.io/priva.html

---

## Internal follow-up

- [ ] User reviews the technical description and public information.
- [ ] User sends the request via official Steamworks support channel.
- [ ] Keep a record of the official reply (date, scope, requirements).
- [ ] If Valve declines or prohibits, do not distribute Steam Lite using
      these protocols; consider the official Windows Steam client under Wine
      or other separately authorized integrations.
- [ ] If Valve approves subject to conditions, implement and document them
      before updating Google Play production.
- [ ] Have appropriate legal counsel review the reply where necessary.

Writing a disclaimer or publishing this draft is **not permission** to
distribute a client reproducing Steam CM/PICS/CDN protocols.
