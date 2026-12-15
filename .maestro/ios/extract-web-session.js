// Reads the web session token from the summary text that copyTextFrom put in maestro.copiedText.
// copyTextFrom keeps only the first 512 characters of an iOS element, so the example app renders the
// token first in its summary.
// The copy may keep, turn into a newline, or drop the whitespace at a WebView line wrap (a wrap right
// after "Web session:" dropped it on CI), and the token may end the copied text, so allow zero or more
// whitespace and require exactly 32 hex characters. Fails with the copied text instead of a null exec.
const text = String(maestro.copiedText || '');
const labelled = /Web session:\s*([a-f0-9]{32})(?![a-f0-9])/.exec(text);

if (!labelled) {
  throw new Error(
    `No 32-character web session token after "Web session:" in the copied text: ${JSON.stringify(text.slice(0, 800))}`,
  );
}

output.webSession = labelled[1];
