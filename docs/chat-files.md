# Chat files

Open the top-right chat options in a regular chat or Bot Chat, then choose **Files**. Use **Images** to browse pictures and **Other files** for documents and other attachments.

**On device** lists files in the Kyllene save folders across conversations. On Android, it uses the app's visible items in `Pictures/Kyllene` and `Download/Kyllene`. Desktop can show files in the conventional Kyllene subfolders of Pictures, Downloads and Documents when the app has access to them. A sandbox can restrict the folders available to Kyllene. Save locations selected elsewhere are available through the device's file browser. Selecting a saved file opens it through the device.

**From chat** shows up to 24 distinct files at a time in the selected tab, newest first. **Show more** looks for up to 24 older matches, reading a bounded number of history pages per tap. It keeps looking from the last page it reached when matching files are sparse. Browsing does not load pages into the transcript or move your place in the chat.

The screen uses the transcript's media parser. It keeps the latest occurrence of each source and avoids listing a generated image again when the reply echoes its path. Images open in the existing viewer. The file rows use the usual preview, save and share actions. External images wait for consent.

Kyllene remembers file names, sources and timestamps on this device as you open chats, receive completed replies or browse older history in Files. Recording these references uses no extra gateway requests and saves no copies of the files. Inline data is skipped. Each gateway, profile and chat has a separate index. Deleting the chat or signing out clears its entries.

If a Bot Chat starts a fresh transcript under the same stored session ID, **From chat** can still list files remembered on this device. It cannot recover files from an earlier transcript that the device never indexed.

The chat section reads the files from their original sources. A removed or expired source can leave an unavailable item in the browser.

While Files is open, the grid keeps the 64 most recently used thumbnails in memory so scrolling back can reuse them. The viewer strip reuses those thumbnails after the same consent check. Opening a full-size picture still loads the original separately.
