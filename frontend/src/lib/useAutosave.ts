"use client";

import { useCallback, useEffect, useRef, useState } from "react";

export type SaveState = { kind: "idle" } | { kind: "saving" } | { kind: "saved" } | { kind: "error"; code: string };

/**
 * NF-03: progress is saved automatically. Saves [value] shortly after the last change while it is
 * [valid]; one save at a time, and a change made during a save is saved right after it. `flush`
 * saves at once (on blur and when the page is hidden), so closing the browser loses nothing.
 * [save] returns an error code, or null on success.
 */
export function useAutosave<T>(value: T, valid: boolean, save: (value: T) => Promise<string | null>, delay = 600) {
  const [state, setState] = useState<SaveState>({ kind: "idle" });
  const latest = useRef(value);
  const savedJson = useRef<string>(JSON.stringify(value));
  const saveRef = useRef(save);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const inFlight = useRef<Promise<void> | null>(null);

  useEffect(() => {
    saveRef.current = save;
  }, [save]);

  /** Saves until what is saved equals the latest value; never two saves at once. */
  const run = useCallback(async () => {
    if (timer.current) clearTimeout(timer.current);
    timer.current = null;
    if (inFlight.current) return inFlight.current;
    if (JSON.stringify(latest.current) === savedJson.current) return;
    const saving = (async () => {
      let json = JSON.stringify(latest.current);
      while (json !== savedJson.current) {
        setState({ kind: "saving" });
        const error = await saveRef.current(latest.current);
        if (error) {
          setState({ kind: "error", code: error });
          break;
        }
        savedJson.current = json;
        setState({ kind: "saved" });
        json = JSON.stringify(latest.current);
      }
    })();
    // Cleared only here, after the assignment: a loop that ended at once must not leave a finished
    // promise behind, which would block every later save while the status still says "saved".
    inFlight.current = saving;
    try {
      await saving;
    } finally {
      if (inFlight.current === saving) inFlight.current = null;
    }
  }, []);

  useEffect(() => {
    latest.current = value;
    const unchanged = JSON.stringify(value) === savedJson.current;
    if (!valid || unchanged) {
      // Nothing to send: an invalid value waits for the form's own message, a value back at the saved one is saved.
      if (timer.current) clearTimeout(timer.current);
      timer.current = null;
      if (!inFlight.current) {
        setState((current) => (current.kind === "saving" ? { kind: unchanged ? "saved" : "idle" } : current));
      }
      return;
    }
    // From the first change on, not after the delay: until then "Gespeichert" would be shown for an edit that
    // hasn't been sent yet, and someone closing the page would believe it was saved.
    setState((current) => (current.kind === "saving" ? current : { kind: "saving" }));
    if (timer.current) clearTimeout(timer.current);
    timer.current = setTimeout(() => void run(), delay);
  }, [value, valid, delay, run]);

  useEffect(() => {
    const onHide = () => {
      if (document.visibilityState === "hidden" && valid) void run();
    };
    document.addEventListener("visibilitychange", onHide);
    window.addEventListener("pagehide", onHide);
    return () => {
      document.removeEventListener("visibilitychange", onHide);
      window.removeEventListener("pagehide", onHide);
    };
  }, [run, valid]);

  const flush = useCallback(() => {
    if (valid) void run();
  }, [run, valid]);

  return { state, flush };
}
