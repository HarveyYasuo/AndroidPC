# Draft — Steam Lite / AndroidPC request for written guidance from Valve

**Status: NOT SENT. No permission or contractual clearance has been obtained.**  
**Reviewed:** 2026-11-15. **Target:** the Steam Lite integration proposed for AndroidPC 0.7.8.  
**Owner action required:** review and submit the message personally. Do not merge or deploy this feature to production based on this draft.

## Proposed official contact route

Steamworks identifies developer support tickets at:
- https://partner.steamgames.com/doc/help/contact
- https://help.steampowered.com/en/wizard/HelpWithPublishing

That route may require Steamworks eligibility or account access. It is **not confirmed** that a publishing support ticket can grant protocol-client licensing. If the form is unavailable or the receiving team is not competent to decide this question, ask Valve for the appropriate legal/licensing or technical-policy contact. A support acknowledgement, automated response or silence **does not constitute permission**.

## Message to send (English)

**Subject:** Request for written permission or policy guidance — independent Android client using Steam CM, PICS and Steam CDN

Hello Valve / Steamworks team,

I develop AndroidPC, an independent Android application that provides a Windows compatibility environment using Wine and Box64. We are evaluating an optional feature currently called **Steam Lite**. Before making this feature available through Google Play, we would like a written determination of whether the proposed implementation is permitted, requires specific prior written consent, or needs to be redesigned.

**Proposed technical scope**

- A user voluntarily initiates sign-in and approves Steam Guard QR authentication.
- The Android client uses third-party Rust components, including `steam-cm-protocol` and `steamroom-client`, to communicate with Steam Connection Managers (CM) and query PICS metadata. **This is not merely an integration with the publicly documented Steam Web API.**
- For content associated with the authenticated user's Steam entitlements, the client may request depot information and content through Steam services/CDN when those services grant access. Downloaded files are checked against available manifest information and stored on the user's device; AndroidPC does not operate a separate game-file distribution server.
- The downloaded Windows files may subsequently be launched by the user through AndroidPC's local Wine/Box64 environment, subject to the applicable game licenses, technical compatibility and DRM.
- An optional refresh token is stored in Android app-private storage using AES-GCM encryption with an Android Keystore-managed key. The user can remove the locally saved session. We can provide further security and data-flow details if required.
- AndroidPC does not claim to be made, approved or sponsored by Valve. The planned Android distribution includes Google Mobile Ads integration, so this is a potentially ad-supported application. We are not proposing to sell Steam game files or redistribute them from our own servers.

**Questions for a written response**

1. **Protocol/client permission.** Does the above third-party Android implementation fall within the restrictions on emulating or redirecting Valve communication protocols in Section 2.G(ii) of the [Steam Subscriber Agreement](https://store.steampowered.com/subscriber_agreement/)? If so, can Valve grant the necessary prior written consent, and through which formal process?
2. **Commercial distribution.** Would distributing this independent feature through Google Play, within an application that contains advertising, require additional permission under Section 2.G(iii), a separate agreement or other Valve policies? Please specify the permitted products, features, distribution channels and conditions, if any.
3. **User entitlements vs. client authorization.** Does successful Steam Guard authentication and service-side access to a particular depot establish only that the **account** may access the content, or does Valve also authorize this **third-party client** to retrieve and install that content? We do **not** assume the latter.
4. **Operational safeguards.** If a third-party client is eligible for authorization, what restrictions apply to CM/PICS/CDN operations, request limits, token/refresh-token storage, revocation, abuse prevention, user disclosure and security auditing?
5. **Game publishers and DRM.** Are additional rights or approvals required from game publishers for this mode of retrieval and local execution, beyond the user's Steam subscription and any game-specific terms? We do not intend to bypass DRM or distribute content without authorization.
6. **Naming and trademarks.** May an independent Android application use the word “Steam” descriptively for this optional feature, including the label “Steam Lite,” with a prominent non-affiliation disclosure? We do not plan to use a Steam logo or other Valve artwork without the required permission. If branding review is separate, please identify the appropriate process.
7. **Supported alternative.** If independent Steam CM/PICS/CDN clients cannot be authorized, is there a Valve-supported API, SDK, integration, or other route that would let users access their legally licensed Windows games within an Android compatibility environment?

If this ticket cannot be decided by your team, could you please direct it to the appropriate Valve contact? We would appreciate a **written answer addressing the proposed protocol-based client and its public Android distribution**, including the applicable terms or the agreement needed for permission. A general answer about the Steam Web API alone would not address our implementation.

We intend to keep the nonofficial protocol-based Steam Lite feature out of public production distribution while these questions remain unresolved.

Public AndroidPC documents:
- https://harveyyasuo.github.io/androidpc/steam.html
- https://harveyyasuo.github.io/priva.html
- https://harveyyasuo.github.io/androidpc/terminos.html

Additional technical documentation or non-sensitive screenshots can be provided privately on request.

Thank you,

AndroidPC development  
Contact: harvey.contact.games@gmail.com

---

## Internal reviewer notes — not part of the message

### Source check

- [Steam Subscriber Agreement, Section 2.G](https://store.steampowered.com/subscriber_agreement/): specifically distinguish Section 2.G(ii) (protocol emulation/redirection) and 2.G(iii) (commercial exploitation). **No conclusion of permission is inferred**; the contractual and legal application to the specific implementation requires an authoritative answer and, where appropriate, qualified legal review.
- [Steam Web API Terms](https://steamcommunity.com/dev/apiterms): its scope is the documented Steam Web API, **not** a blanket license for Steam CM/PICS/CDN implementations.
- [Steam branding guidance](https://partner.steamgames.com/doc/marketing/branding): logo and brand restrictions are independent of protocol permission.
- [Steamworks contact documentation](https://partner.steamgames.com/doc/help/contact): publishes a developer support ticket route, **not** an express authorization channel for independent client licensing.
- Code basis: `native/steam-lite/Cargo.toml`, `auth.rs`, `depot.rs`, download pipeline, `SteamLiteSessionVault.kt` and `docs/STEAM_LITE_LEGAL_REVIEW_076.md`. Confirm the description against the exact release candidate before sending.

### Before submitting

- [ ] Confirm that the architecture and advertising/distribution statements match the current AndroidPC release candidate.
- [ ] Confirm the developer name and reply-to address are appropriate; do not link the private AndroidPC GitHub repository to an outside reviewer as if it were public.
- [ ] Use the official Steamworks support route only if eligible; otherwise request routing through an official Valve channel. Do not treat a community reply as binding permission.
- [ ] Never attach Steam passwords, session tokens, refresh tokens, Steam Guard QR values, private Steam IDs, API keys, or users' private files.
- [ ] Submit only when the developer chooses to do so; record the route, date, ticket identifier and verbatim response securely.
- [ ] Ask for explicit scope, product, monetization, permitted communications and any written-authorization conditions if Valve responds affirmatively.
- [ ] If Valve declines, prohibits, or provides no sufficient authorization, do not deploy the custom CM/PICS/CDN feature; separately assess alternatives, including use of the official Windows Steam client, without presuming those alternatives are automatically approved.
- [ ] Seek qualified legal advice when necessary. GitHub/Google Play approval and published disclaimers are not a substitute for Valve's contractual authorization.

**Release gate: BLOCKED / NOT CLEARED** until the legal-protocol question is appropriately resolved. This draft has not been sent and is not a legal opinion.
