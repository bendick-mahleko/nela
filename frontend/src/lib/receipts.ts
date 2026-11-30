import { browserApi, idempotencyKey, problemCode, type Receipt } from "@/lib/api/browser";

type UploadType =
  "application/pdf" | "application/xml" | "text/xml" | "image/jpeg" | "image/png" | "image/heic" | "image/webp";

const TYPES: UploadType[] = [
  "application/pdf",
  "application/xml",
  "text/xml",
  "image/jpeg",
  "image/png",
  "image/heic",
  "image/webp",
];

/** Files the receipt input accepts: PDF, e-invoice XML and photos (also from the phone camera). */
export const RECEIPT_ACCEPT =
  "application/pdf,.pdf,application/xml,text/xml,.xml,image/jpeg,image/png,image/heic,image/webp";

export const MAX_RECEIPT_BYTES = 20 * 1024 * 1024;

/** The declared type of a file; browsers often leave XML and HEIC untyped. */
export function receiptType(file: File): UploadType | null {
  if ((TYPES as string[]).includes(file.type)) return file.type as UploadType;
  const name = file.name.toLowerCase();
  if (name.endsWith(".xml")) return "application/xml";
  if (name.endsWith(".pdf")) return "application/pdf";
  if (name.endsWith(".heic")) return "image/heic";
  return null;
}

export type UploadOutcome = { receipt: Receipt } | { error: string };

/**
 * Uploads a receipt like ERIKA's intake: announce it, send the file straight to object storage with
 * the pre-signed link (the API never holds the bytes), confirm, then wait for the virus scan and the
 * e-invoice reader (CE-02).
 */
export async function uploadReceipt(file: File): Promise<UploadOutcome> {
  const contentType = receiptType(file);
  if (!contentType) return { error: "UNSUPPORTED_TYPE" };
  if (file.size === 0) return { error: "EMPTY" };
  if (file.size > MAX_RECEIPT_BYTES) return { error: "RECEIPT_TOO_LARGE" };

  const started = await browserApi.POST("/receipts", {
    params: { header: { "Idempotency-Key": idempotencyKey() } },
    body: { fileName: file.name, size: file.size, contentType },
  });
  if (started.error || !started.data) return { error: problemCode(started.error) };
  const { receipt, uploadUrl, uploadHeaders } = started.data;

  try {
    const put = await fetch(uploadUrl, { method: "PUT", headers: uploadHeaders, body: file });
    if (!put.ok) return { error: "UPLOAD_FAILED" };
  } catch {
    return { error: "UPLOAD_FAILED" };
  }

  const completed = await browserApi.POST("/receipts/{receiptId}/complete", {
    params: { path: { receiptId: receipt.id } },
  });
  if (completed.error) return { error: problemCode(completed.error) };

  const deadline = Date.now() + 90_000;
  while (Date.now() < deadline) {
    const { data } = await browserApi.GET("/receipts/{receiptId}", { params: { path: { receiptId: receipt.id } } });
    if (data && (data.state === "READY" || data.state === "REJECTED")) return { receipt: data };
    await new Promise((resolve) => setTimeout(resolve, 1000));
  }
  return { error: "SCAN_TIMEOUT" };
}
