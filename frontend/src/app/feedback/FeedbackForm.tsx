"use client";

import { useTranslations } from "next-intl";
import { useRef, useState, type FormEvent } from "react";
import { ErrorAlert, Field, SelectField, SubmitButton } from "@/components/forms";
import { browserApi, idempotencyKey, problemCode } from "@/lib/api/browser";
import { toApiDecimal } from "@/lib/decimal";

type Topic = "GENERAL" | "BUG" | "PRICE" | "TRACE_APPENDIX";

export function FeedbackForm() {
  const t = useTranslations("Beta");
  const [topic, setTopic] = useState<Topic>("GENERAL");
  const [message, setMessage] = useState("");
  const [price, setPrice] = useState("");
  const [trace, setTrace] = useState<"" | "yes" | "no">("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [sent, setSent] = useState(false);
  const key = useRef(idempotencyKey());

  async function send(e: FormEvent) {
    e.preventDefault();
    setError(null);
    const priceOpinion = price.trim() === "" ? undefined : toApiDecimal(price);
    if (priceOpinion === null) return setError(t("priceInvalid"));
    setBusy(true);
    const { error: problem } = await browserApi.POST("/feedback", {
      params: { header: { "Idempotency-Key": key.current } },
      body: {
        topic,
        message,
        page: document.referrer ? new URL(document.referrer).pathname.slice(0, 200) : undefined,
        priceOpinion,
        traceAppendixWanted: trace === "" ? undefined : trace === "yes",
      },
    });
    setBusy(false);
    if (problem) {
      key.current = idempotencyKey();
      return setError(problemCode(problem) === "FEEDBACK_EMPTY" ? t("feedbackEmpty") : t("feedbackError"));
    }
    setSent(true);
  }

  if (sent) {
    return (
      <p role="status" className="rounded border border-green-700 bg-green-50 px-4 py-3 text-green-900">
        {t("feedbackThanks")}
      </p>
    );
  }
  return (
    <form onSubmit={send} className="flex flex-col gap-4">
      <SelectField
        id="feedback-topic"
        label={t("topic")}
        value={topic}
        onChange={(e) => setTopic(e.target.value as Topic)}
      >
        {(["GENERAL", "BUG", "PRICE", "TRACE_APPENDIX"] as Topic[]).map((x) => (
          <option key={x} value={x}>
            {t(`topics.${x}`)}
          </option>
        ))}
      </SelectField>
      <div className="space-y-1">
        <label htmlFor="feedback-message" className="block font-medium">
          {t("message")}
        </label>
        <textarea
          id="feedback-message"
          rows={5}
          maxLength={4000}
          className="block w-full rounded border border-slate-500 px-3 py-2"
          value={message}
          onChange={(e) => setMessage(e.target.value)}
        />
      </div>
      <Field
        id="feedback-price"
        label={t("priceQuestion")}
        hint={t("priceHint")}
        inputMode="decimal"
        value={price}
        onChange={(e) => setPrice(e.target.value)}
      />
      <fieldset className="space-y-2">
        <legend className="font-medium">{t("traceQuestion")}</legend>
        {(["yes", "no", ""] as const).map((v) => (
          <label key={v || "none"} className="flex items-center gap-2">
            <input
              type="radio"
              name="feedback-trace"
              checked={trace === v}
              onChange={() => setTrace(v)}
              className="h-5 w-5"
            />
            {t(`trace.${v || "none"}`)}
          </label>
        ))}
      </fieldset>
      <ErrorAlert message={error} />
      <div>
        <SubmitButton busy={busy}>{t("send")}</SubmitButton>
      </div>
    </form>
  );
}
