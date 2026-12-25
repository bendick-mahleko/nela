/**
 * Reads a CSV file as German Excel saves it: "CSV UTF-8" (with a byte-order mark) or the older
 * "CSV (Trennzeichen-getrennt)", which is Windows-1252. `File.text()` always decodes UTF-8 and would
 * turn "Müller" from the latter into "M�ller" without any error, so bytes that aren't valid UTF-8 are
 * read as Windows-1252 instead.
 */
export async function readCsvFile(file: Blob): Promise<string> {
  const bytes = new Uint8Array(await file.arrayBuffer());
  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    return new TextDecoder("windows-1252").decode(bytes);
  }
}
