package com.opencall.relay.share

import androidx.core.content.FileProvider

/**
 * Share OpenCall: a FileProvider subclass of its own (authority
 * `${applicationId}.share`, see the manifest entry) so the share-sheet APK
 * copy is exposed through a provider whose paths file covers cacheDir/share/
 * only, independent of the attachments provider.
 */
class ShareFileProvider : FileProvider()
