# Translating NetMerge

Every text the app shows is in `app/src/main/res/values/strings.xml` (English, the default). No other language is
included yet; adding one needs no code change.

## Adding a language

1. Copy `app/src/main/res/values/strings.xml` to `app/src/main/res/values-xx/strings.xml`, where `xx` is the
   language's code (`de`, `fr`, `es`, `pt-rBR`, `ar`, ...).
2. Translate the text between the tags. Keep the `name="..."` values as they are.
3. Leave out what stays the same: a string marked `translatable="false"`, and any string the language would not
   change. Android shows the English text for anything missing.
4. Open a pull request. CI builds the app with the new language.

## Rules for the text

- **Placeholders** such as `%1$s` (a text) and `%1$d` (a number) are filled in by the app. Keep each one; move them
  where the sentence needs them (`%2$d` may come before `%1$d`).
- `%%` is a percent sign.
- Write an apostrophe as `\'` and a double quote as `\"`; `&amp;` is `&`.
- **Plurals** (`<plurals>`): give the forms your language uses (`zero`, `one`, `two`, `few`, `many`, `other`).
- The comments above a string say where it is shown and what its placeholders are.
- "NetMerge", "Wi-Fi", "VPN" and "Mbps" are usually kept as they are.
- Short texts (tabs, the switch, the quick settings tile) have little room: keep them short.

## Right-to-left languages

The app is set up for right-to-left languages (Arabic, Hebrew, Persian, Urdu): Android mirrors the screens by itself.

## Texts the tests look for

Test scripts (`ci/*.sh`) and tests (`app/src/androidTest`) run on an English emulator and look for some English texts
(their comments in `strings.xml` say so). Translations do not affect them; change the English of those strings only
together with the tests. NetMerge's own log (`files/events.log`) stays in English in every language.
