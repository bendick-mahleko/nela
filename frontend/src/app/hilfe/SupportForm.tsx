"use client";

import { useTranslations } from "next-intl";
import { useRef, useState, type FormEvent } from "react";
import { ErrorAlert, SelectField, SubmitButton } from "@/components/forms";
import { browserApi, idempotencyKey, problemCode, type SupportTopic } from "@/lib/api/browser";

const TOPICS: SupportTopic[] = ["QUESTION", "PROBLEM", "STATEMENT", "ACCOUNT"];

export function SupportForm() {
  const t = useTranslations("Support");
  const [topic, setTopic] = useState<SupportTopic>("QUESTION");
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [sent, setSent] = useState(false);
  const key = useRef(idempotencyKey());

  async function send(e: FormEvent) {
    e.preventDefault();
    setError(null);
    if (message.trim() === "") return setError(t("empty"));
    setBusy(true);
    const { error: problem } = await browserApi.POST("/support", {
      params: { header: { "Idempotency-Key": key.current } },
      body: {
        topic,
        message,
        page: document.referrer ? new URL(document.referrer).pathname.slice(0, 200) : undefined,
      },
    });
    setBusy(false);
    if (problem) {
      key.current = idempotencyKey();
      return setError(problemCode(problem) === "SUPPORT_MESSAGE_EMPTY" ? t("empty") : t("error"));
    }
    setSent(true);
  }

  if (sent) {
    return (
      <p role="status" className="rounded border border-green-700 bg-green-50 px-4 py-3 text-green-900">
        {t("thanks")}
      </p>
    );
  }
  return (
    <form onSubmit={send} className="flex flex-col gap-4">
      <SelectField
        id="support-topic"
        label={t("topic")}
        value={topic}
        onChange={(e) => setTopic(e.target.value as SupportTopic)}
      >
        {TOPICS.map((x) => (
          <option key={x} value={x}>
            {t(`topics.${x}`)}
          </option>
        ))}
      </SelectField>
      <div className="space-y-1">
        <label htmlFor="support-message" className="block font-medium">
          {t("message")}
        </label>
        <textarea
          id="support-message"
          rows={6}
          maxLength={4000}
          aria-describedby="support-message-hint"
          className="block w-full rounded border border-slate-500 px-3 py-2"
          value={message}
          onChange={(e) => setMessage(e.target.value)}
        />
        <p id="support-message-hint" className="text-sm text-slate-700">
          {t("messageHint")}
        </p>
      </div>
      <ErrorAlert message={error} />
      <div>
        <SubmitButton busy={busy}>{t("send")}</SubmitButton>
      </div>
    </form>
  );
}
