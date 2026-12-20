# Downloaded card faces

iOS and Android prefer the shared collection at `https://faces.cardb.al/`.
Every default has a `default.png`; alternate designs live beside it and are
listed in the manifest. The collection is maintained in
[iebb/card-faces](https://github.com/iebb/card-faces) and Cloudflare Pages rebuilds
from `master` on push.

Only Suica, PASMO, ICOCA, T-money and EZL remain bundled as offline fallbacks.
The other regional, retail and specialty faces download when used. There is no
usage telemetry behind this selection.
Every retained fallback is an indexed PNG under 40,000 bytes with at
most 24 colors.

The apps cache the manifest for a day and download individual PNGs on demand,
checking their byte count and SHA-256. Cached art works offline. A missing face
uses its retained bundle where available, otherwise the card's existing color
appearance. Fallbacks are not cached under remote tokens, so a pending download
can replace them. The project's `card-faces.pages.dev` hostname and raw GitHub
mirror the same paths.

Old bundle identifiers, including the selected blue La Carte alternate, resolve
to their published tokens. iOS migrates those selections on launch/save and
after the catalog refresh; Android resolves them when rendering. Custom photos,
remote alternates and explicit color-only choices are preserved. Downloaded
files stay outside the backed-up custom-photo directory.

Both platforms open card-face selection in a sheet with Presets, Gallery and
Take a Photo tabs. Presets use a lazy grid: after the color option, designs for
the physical card's type come first, followed by other cards for the same city
in the same region. Unrelated presets appear in a separate group below.
City matches use the catalog's city codes or nonempty localized city names.
Legacy Chinese transit records can fall back to their saved issuing-city name
when the card type and city codes are unavailable. This fallback requires a
Chinese transit application AID and an unambiguous city match.
The card's current artwork does not affect this order: a Shanghai card wearing
Suica artwork still offers Shanghai designs first.
Opening the picker preserves the current selection, including color-only mode.
It hides duplicate bundled tiles once those designs are in the catalog.

The search field on Presets filters the existing groups as you type. Each
space-separated term must occur in a card, city or design name on the same
preset. Names in any available language match, regardless of the app language;
for example, `香港 child` can find an Octopus child design. Letter case and
full-width Latin characters do not affect matching. Search uses names already
available on the device, including bundled preset names. It does not search
card numbers, saved photos, file names or the details of a saved card.

Filtering hides the color option and empty groups without changing the selected
face. A result with a design name uses that name even for the default variant:
`Octopus adult` distinguishes Standard Adult from With text: Standard Adult.
Clearing the field restores the original choices, titles and order.
Return dismisses the keyboard without choosing a design. Switching to Gallery
or Take a Photo hides search but keeps the query until the sheet closes or the
card changes. The query is not sent to a server or saved with the wallet.

Gallery contains previously saved card photos and opens the system photo picker
to import another. Take a Photo requires an explicit capture action. Imported
and captured images use the existing `CardFaces` storage and backup format;
remote preset downloads remain outside backups. Cancelling photo selection or
capture leaves the current face unchanged. On iOS the sheet dismisses before
the camera or crop editor opens; camera permission is requested only when the
capture button is pressed. Devices without a camera direct users to Gallery.
Opening either picker refreshes its catalog so newly published and withdrawn
designs are reflected without waiting for the normal daily refresh.
The curated Korean collection offers five T-money designs/backgrounds and five
EZL/Cashbee designs including the yellow default. Research references and the visual preview live in the
artwork repository.
The collection also includes Standard Adult, Child and Elder Octopus fronts for
Hong Kong, with separate text alternatives. Both clients discover these through
the shared manifest and match the `Octopus` family without bundled artwork.

Default artwork prefers no text, with an exception for lettering used as
decoration, such as PASMO's train and bus motif. Ordinary names, service labels,
numbers and small print remain in the text alternatives. PASMO also offers its
fully cleaned face as `no-text.png`; existing explicit text selections keep
working. The bundled PASMO fallback matches the decorative default.

Variants dominated by licensed third-party characters or artwork are withdrawn
from the published choices. The optional schema-2 `retiredDesigns` map redirects
their stored tokens to a published default of the same card type. iOS migrates
those selections and Android resolves them for display and in the picker.
Custom photos and explicit color-only choices are preserved.
