# Steam Lite / AndroidPC — request for Valve guidance and submission record

**Status: SUBMITTED — RESPONSE PENDING. No permission or contractual clearance has been obtained.**  
**Reviewed:** 2026-11-15. **Target:** the Steam Lite integration proposed for AndroidPC 0.7.8.  
**Submission record:** The developer reported confirmation of submission by Steam Support. The ticket contents and authenticated Steam status have **not** been independently checked via this GitHub-only update. The preserved message below is the approved draft, not a proven byte-for-byte copy of the submitted form.

| Field | Value |
| --- | --- |
| Channel | Steamworks Support — Steam Distribution (reported) |
| Date/time | 2026-11-15, 21:48 America/Bogota (reported) |
| Ticket | `HT-HFDF-M9JW-5VRY` |
| Official ticket | https://help.steampowered.com/en/wizard/HelpRequest/HT-HFDF-M9JW-5VRY |
| Confirmation | "Your help request has been submitted to Steam Support." (reported) |
| Submitted copy | `Valve_AndroidPC_078_Ticket_HT-HFDF-M9JW-5VRY.md` (reported; not attached to this PR) |
| Valve decision | **PENDING** — submission receipt is not legal authorization |

**Next action:** await Valve's response in **the existing ticket**; do not create a duplicate ticket. Save the exact reply/date and assess its scope (protocol use, distribution, advertising and marks) before changing the release decision. Do not publish or merge the protocol-based feature on the basis of the acknowledgement alone.

## Proposed official contact route

Steamworks identifies developer support tickets at:
- https://partner.steamgames.com/doc/help/contact
- https://help.steampowered.com/en/wizard/HelpWithPublishing

That route may require Steamworks eligibility or account access. It is **not confirmed** that a publishing support ticket can grant protocol-client licensing. If the form is unavailable or the receiving team is not competent to decide this question, ask Valve for the appropriate legal/licensing or technical-policy contact. A support acknowledgement, automated response or silence **does not constitute permission**.

## Approved English draft (historical; submitted version not independently compared)

**Subject:** Request for written permission or policy guidance — independent Android client using Steam CM, PICS and Steam CDN

Hello Valve / Steamworks team,

I develop AndroidPC, an independent Android application that provides a Windows compatibility environment using Wine and Box64. We are evaluating an optional feature currently called **Steam Lite**. It is a **library-only, user-initiated integration**, not a game store. We would appreciate written guidance on whether its particular protocol-based implementation can be offered through Google Play, whether Valve requires prior written consent, or whether the design needs to change.

**Proposed technical scope**

- A user voluntarily initiates sign-in and approves Steam Guard QR authentication.
- **Library-only scope:** the interface presents titles returned by Steam as part of that authenticated account's library. The user chooses a title from that library to inspect its available depots. The feature does **not** provide a Steam Store browser, a catalogue search for games outside the user's library, purchases, license acquisition or game gifting; such functionality is not planned.
- The Android client uses third-party Rust components, including `steam-cm-protocol` and `steamroom-client`, to communicate with Steam Connection Managers (CM) and query PICS metadata. **This is not merely an integration with the publicly documented Steam Web API.**
- For a title selected from that user's Steam library, the client may request PICS/depot information and then request access to specific depot content through Steam services/CDN. This path requires a live authenticated session or previously scoped authorization, plus a fresh server-side depot-key/access decision; listing a title does not by itself grant a download. When access is granted, the files are checked against manifest information and stored on the user's device. AndroidPC does not operate a separate game-file distribution server.
- The downloaded Windows files may subsequently be launched by the user through AndroidPC's local Wine/Box64 environment, subject to the applicable game licenses, technical compatibility and DRM.
- An optional refresh token is stored in Android app-private storage using AES-GCM encryption with an Android Keystore-managed key. The user can remove the locally saved session. We can provide further security and data-flow details if required.
- AndroidPC does not claim to be made, approved or sponsored by Valve. The planned Android distribution includes Google Mobile Ads integration, so this is a potentially ad-supported application. We are not proposing to sell Steam game files or redistribute them from our own servers.

**Questions for a written response**

1. **Protocol/client permission.** Given that this is a **library-only client** with no external game search, acquisition or redistribution service, does its communication with Steam CM, PICS and CDN constitute restricted protocol emulation or redirection under Section 2.G(ii) of the [Steam Subscriber Agreement](https://store.steampowered.com/subscriber_agreement/)? If Valve considers this use restricted, is there a written-authorization process or a documented exception applicable to this precise use?
2. **Commercial distribution.** Would distributing this independent feature through Google Play, within an application that contains advertising, require additional permission under Section 2.G(iii), a separate agreement or other Valve policies? Please specify the permitted products, features, distribution channels and conditions, if any.
3. **User entitlements vs. client authorization.** When the user selects a game from their own Steam library, completes Steam Guard authentication and Valve's service grants access to the specific depot, is that sufficient to authorize retrieval through an **independent third-party client**, or does it establish only an entitlement of the **account**? We do **not** assume successful authentication creates a separate license for independent client software.
4. **Operational safeguards.** If a third-party client is eligible for authorization, what restrictions apply to CM/PICS/CDN operations, request limits, token/refresh-token storage, revocation, abuse prevention, user disclosure and security auditing?
5. **Game publishers and DRM.** Are additional rights or approvals required from game publishers for this mode of retrieval and local execution, beyond the user's Steam subscription and any game-specific terms? We do not intend to bypass DRM or distribute content without authorization.
6. **Naming and trademarks.** May an independent Android application use the word “Steam” descriptively for this optional feature, including the label “Steam Lite,” with a prominent non-affiliation disclosure? We do not plan to use a Steam logo or other Valve artwork without the required permission. If branding review is separate, please identify the appropriate process.
7. **Supported alternative.** If independent Steam CM/PICS/CDN clients cannot be authorized, is there a Valve-supported API, SDK, integration, or other route that would let users access their legally licensed Windows games within an Android compatibility environment?

If this ticket cannot be decided by your team, could you please direct it to the appropriate Valve contact? We would appreciate a **written answer addressing the proposed protocol-based client and its public Android distribution**, including the applicable terms or the agreement needed for permission. A general answer about the Steam Web API alone would not address our implementation.

We have not identified an express public authorization covering this particular independent Steam CM/PICS/CDN implementation. This inquiry is intended to clarify the position before deciding how to distribute the feature.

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

### Submission and follow-up checklist

- [ ] Confirm that the architecture and advertising/distribution statements match the current AndroidPC release candidate.
- [ ] Confirm the developer name and reply-to address are appropriate; do not link the private AndroidPC GitHub repository to an outside reviewer as if it were public.
- [ ] Use the official Steamworks support route only if eligible; otherwise request routing through an official Valve channel. Do not treat a community reply as binding permission.
- [ ] Never attach Steam passwords, session tokens, refresh tokens, Steam Guard QR values, private Steam IDs, API keys, or users' private files.
- [x] The developer reported submission and provided Steam's acknowledgement and ticket identifier. **Record awaiting independent authenticated verification.**
- [ ] Save Valve's eventual reply and compare its exact scope against the submitted architecture.
- [ ] Verify that all publicly described restrictions remain true in the release candidate: no store search, no unowned-title lookup, no acquisition of licenses and no separate redistribution server.
- [ ] Ask for explicit scope, product, monetization, permitted communications and any written-authorization conditions if Valve responds affirmatively.
- [ ] If Valve declines, prohibits, or provides no sufficient authorization, do not deploy the custom CM/PICS/CDN feature; separately assess alternatives, including use of the official Windows Steam client, without presuming those alternatives are automatically approved.
- [ ] Seek qualified legal advice when necessary. GitHub/Google Play approval and published disclaimers are not a substitute for Valve's contractual authorization.

**Internal publication risk gate: NOT CLEARED.** As a conservative project risk decision, public distribution should not be presented as contractually authorized without adequate evidence. This is **not** a claim that Valve expressly mandates every developer to submit a support ticket, nor a claim of a proven violation. This submitted-ticket record does not establish authorization and is not a legal opinion.
