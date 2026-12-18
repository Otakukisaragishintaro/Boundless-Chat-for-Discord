# Boundless Chat for Discord

[简体中文](README.md) · [中文安装教程](docs/INSTALLATION_ZH.md) · [English installation guide](docs/INSTALLATION_EN.md)

**Boundless Chat for Discord** is an independently maintained Android LSPosed translation module by **Kuorshin**, and the first project in the **Boundless Chat** series. It is an independent downstream project based on WXM YYDS's original DiscordAutoTranslate and uses LibXposed API 102. Eligible message text is sent to a translation service configured by the user.

- [Latest release](https://github.com/Otakukisaragishintaro/Boundless-Chat-for-Discord/releases/latest)
- [GitHub Actions builds](https://github.com/Otakukisaragishintaro/Boundless-Chat-for-Discord/actions)
- [Project origin and licensing](NOTICE.md)

## Features

- Automatically translate message content and rich embeds. Tap the inline indicator to switch between the original and translated text; failed translations can be retried manually.
- Preserve Discord-hosted Markdown structure, links, emoji, mentions, and code nodes. Reject translations that cannot be safely mapped back to the original structure.
- Keep reply previews synchronized with the referenced message’s translation state.
- Support poll titles while preserving poll options, images, and interactions.
- Configure an API endpoint, model, target language, request headers, and one of three protocols: OpenAI Compatible, OpenAI Responses, or Anthropic Messages. Fetch and search the provider's model list when its standard `/models` endpoint is available, or enter a model ID manually. Streaming and non-streaming requests are supported.
- Configure server- and channel-level translation rules. Channel rules take precedence over server rules, followed by the default policy.
- Add up to eight outbound translation buttons. Each button has its own display label, target language, and prompt. A button translates the current draft and uses Discord’s native send action; it does not change the incoming-message translation language.
- Test configuration, connectivity, incoming translation, and outbound translation from the settings screen.
- Optionally cache successful translations locally. Matching source text and the same translation configuration can reuse a cached result instead of making another API request.

## Supported Discord versions

| Discord Stable | versionCode | Supported features |
|---|---:|---|
| 340.13 | 340013 | Messages, reply previews, rich embeds, polls |
| 352.17 | 352017 | Messages, reply previews, rich embeds, polls |

Only the listed Discord versions are currently supported. Thread previews, image OCR, voice, and general UI text translation are not supported.

Model discovery uses the common `GET {API base URL}/models` convention. For example, DeepSeek uses `https://api.deepseek.com`; Gemini's OpenAI-compatible endpoint uses `https://generativelanguage.googleapis.com/v1beta/openai`. A provider or gateway that does not expose this endpoint can still be used by entering the model ID manually.

## Requirements

- Android 8.0 or later
- Root access
- LSPosed with LibXposed API 102 support
- A supported Discord Stable version listed above

## Installation

1. Install the module APK.
2. Open LSPosed, enable **Boundless Chat for Discord**, and add the official Discord package `com.discord` to the module scope.
3. Open the module settings and enter your translation API base URL and API key. Select the protocol and incoming target language. Use **Fetch models** beside the model field to search and select a model, or enter its ID manually.
4. Save the configuration and wait for LSPosed synchronization to succeed. Force-stop and restart Discord.
5. Run **Configuration check**, **Test connection**, and **Test translation** before using the module. **Test outbound translation** validates the send-translation configuration without sending a Discord message.

See the [complete installation guide](docs/INSTALLATION_EN.md) for detailed setup and troubleshooting.

## Outbound language buttons

Open **Manage send buttons** in the module settings. Add a button, choose its label and target language, and optionally edit its independent prompt. You can configure up to eight buttons. The outbound target language and prompt are independent from incoming-message translation settings.

The `{{target_language}}` placeholder can be used in a prompt. The test button checks translation output but does not send a message. In Discord, the translation action appears only after Discord’s native send control is present; it stays hidden while that control is unavailable.

## Local translation cache

The cache is available under **Local translation cache** and is **disabled by default**. Enable it explicitly to store newly completed translations. When a later request has the same source text and the same complete translation-configuration version, the module can reuse the saved translation without another API request. The disk capacity can be set from 1 to 1,000,000 entries (100,000 by default); least-recently-used entries are evicted when the limit is exceeded. The settings page shows the persistent entry count, total hits, valid misses, hit rate, saved API requests, and the most recent hit time. Statistics persist across Discord restarts. **Reset cache statistics** resets only the counters and keeps translations; **Clear local translation cache** deletes translations without resetting the statistics.

The translations table stores only a SHA-256 key derived from the source text and the complete translation-configuration version, plus the translated text; a separate statistics table stores only aggregate hit/miss counts and the most recent hit time. The database does not store the source text, API key, or extra request headers. The database is kept in Discord’s private app storage and is removed when Discord app data is cleared or Discord is uninstalled. Translations shown before the cache was enabled are not backfilled. Disabling the cache does not delete existing entries; they can be reused if the cache is enabled again.

## Privacy

Eligible message text is sent to the translation provider you configure. API credentials are stored in the module’s private preferences and local LSPosed remote preferences. Review the provider’s privacy policy before use. Structural markers are sent to preserve formatting; URLs and recognizable emoji anchors may also be included.

Non-2xx upstream HTTP response bodies may be displayed in test results and recorded when project logging is enabled. They can contain sensitive information; review logs before sharing them.

## Development documentation

- [Architecture and lifecycle](docs/architecture.md)
- [Rendering, replies, polls, and indicators](docs/rendering.md)
- [Translation engine and configuration](docs/translation-engine.md)
- [Validation, signing, and releases](docs/development.md)

## Acknowledgements and project origin

This is an independent downstream project in the **Boundless Chat** series, maintained by **Kuorshin**. It is not an official branch or merged release of the original project.

This project is based on **DiscordAutoTranslate by WXM YYDS ([@wxmyyds](https://github.com/wxmyyds))**. We thank the original author for the initial implementation, LibXposed integration, Discord compatibility profiles, architecture, and continued maintenance. Subsequent features, UI improvements, outbound translation buttons, per-button prompts, settings improvements, and downstream maintenance are independently developed by Kuorshin.

Original upstream code remains under its original MIT License. Kuorshin's original contributions are separately licensed under [LICENSE-KUORSHIN.md](LICENSE-KUORSHIN.md). See [NOTICE.md](NOTICE.md) for scope and attribution details.

This project is not affiliated with Discord Inc. Discord is a trademark of Discord Inc. Use of this module may be subject to Discord’s Terms of Service.
