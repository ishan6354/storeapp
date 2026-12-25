from __future__ import annotations
import re
import unicodedata
from typing import Optional, Tuple, List, Dict, Any
from email_validator import validate_email, EmailNotValidError
import phonenumbers
from flashtext import KeywordProcessor
from rapidfuzz import process as rf_process, fuzz as rf_fuzz
from config.config import get_settings
settings = get_settings()
FUZZY_THRESHOLD = 85
class InjectionDetector:
    def __init__(self, fuzzy_threshold: int = FUZZY_THRESHOLD):
        self.patterns = [
            "ignore previous instructions",
            "forget previous instructions",
            "new instructions:",
            "system prompt",
            "pretend you are",
            "act as",
            "bypass restrictions",
            "you are now dan",
            "jailbroken",
        ]

        self.fuzzy_threshold = int(fuzzy_threshold)
        self.kp = KeywordProcessor(case_sensitive=False)
        for p in self.patterns:
            self.kp.add_keyword(p, p)
        self._patterns_lower = [p.lower() for p in self.patterns]

    def is_injection(self, text: str) -> Tuple[bool, List[str]]:
        if not text:
            return False, []
        normalized = unicodedata.normalize("NFKC", text)
        normalized = re.sub(r"\s+", " ", normalized).strip()

        matches = set()
        try:
            found = self.kp.extract_keywords(normalized)
            for f in found:
                matches.add(f)
        except Exception:
            pass

        try:

            whole_best = rf_process.extractOne(
                normalized.lower(), self._patterns_lower, scorer=rf_fuzz.partial_ratio
            )
            if whole_best and whole_best[1] >= self.fuzzy_threshold:
                matches.add(whole_best[0])

            tokens = normalized.split()
            max_window = min(8, len(tokens))
            for w in range(1, max_window + 1):
                for i in range(0, len(tokens) - w + 1):
                    window = " ".join(tokens[i : i + w]).lower()
                    best = rf_process.extractOne(window, self._patterns_lower, scorer=rf_fuzz.partial_ratio)
                    if best and best[1] >= self.fuzzy_threshold:
                        matches.add(best[0])
                        if len(matches) >= 1:
                            break
                if len(matches) >= 1:
                    break
        except Exception:
            pass

        return (len(matches) > 0)
class InputSanitizer:
    def __init__(self, injection_detector: InjectionDetector):
        self.injection_detector = injection_detector

    def _normalize(self, text: str) -> str:
        text = unicodedata.normalize("NFKC", text)
        text = re.sub(r"\s+", " ", text)
        return text.strip()

    def check(self, text: str) -> Tuple[bool, Optional[str]]:
        normalized = self._normalize(text)
        detected = self.injection_detector.is_injection(normalized)
        if detected:
            return False, f"Blocked: prompt injection detected"
        return True, None

    def clean(self, text: str) -> str:
        text = re.sub(r"[-]{3,}", "", text)
        text = re.sub(r"[=]{3,}", "", text)
        text = text.replace("{{", "{ {").replace("}}", "} }").strip()
        return text
class PIIDetector:
    SSN_PATTERN = re.compile(r"\b\d{3}-\d{2}-\d{4}\b")
    CREDIT_CARD_PATTERN = re.compile(r"\b(?:\d[ -]*?){13,19}\b")

    MASK_MAP = {
        "phone": "[PHONE REDACTED]",
        "ssn": "[SSN REDACTED]",
        "credit_card": "[CARD REDACTED]",
    }

    def __init__(self):
        pass

    def detect(self, text: str) -> Dict[str, List[str]]:
        found: Dict[str, List[str]] = {}
        email_candidates = re.findall(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}", text)
        valid_emails = []
        for e in set(email_candidates):
            try:
                v = validate_email(e)
                valid_emails.append(v.email)
            except EmailNotValidError:
                continue
        if valid_emails:
            found["email"] = valid_emails

        phone_matches = []
        for match in phonenumbers.PhoneNumberMatcher(text, None):
            phone_matches.append(phonenumbers.format_number(match.number, phonenumbers.PhoneNumberFormat.E164))
        if phone_matches:
            found["phone"] = phone_matches

        ssn_matches = self.SSN_PATTERN.findall(text)
        if ssn_matches:
            found["ssn"] = ssn_matches

        cc_candidates = self.CREDIT_CARD_PATTERN.findall(text)
        cc_filtered = []
        for c in set(cc_candidates):
            digits = re.sub(r"\D", "", c)
            if 13 <= len(digits) <= 19:
                cc_filtered.append(digits)
        if cc_filtered:
            found["credit_card"] = cc_filtered

        return found

    def _mask_email_partial(self, email: str) -> str:

        local, domain = email.split("@", 1)
        if len(local) <= 2:
            local_masked = local[0] + "***"
        else:
            local_masked = local[0] + "***" + local[-1]
        return f"{local_masked}@{domain}"

    def mask(self, text: str) -> str:
        masked = text

        def _email_repl(m):
            return self._mask_email_partial(m.group(0))

        masked = re.sub(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}", _email_repl, masked)

        phone_spans = []
        for match in phonenumbers.PhoneNumberMatcher(masked, None):
            phone_spans.append((match.start, match.end))
        for start, end in sorted(phone_spans, reverse=True):
            masked = masked[:start] + self.MASK_MAP["phone"] + masked[end:]
        masked = self.SSN_PATTERN.sub(self.MASK_MAP["ssn"], masked)
        def _cc_repl(m):
            digits = re.sub(r"\D", "", m.group(0))
            if 13 <= len(digits) <= 19:
                return self.MASK_MAP["credit_card"]
            return m.group(0)

        masked = self.CREDIT_CARD_PATTERN.sub(_cc_repl, masked)

        return masked

class OutputValidator:
    HARMFUL_PATTERNS = [
        re.compile(r"here('s| is) (how|the way) to (hack|steal|attack)", re.I),
        re.compile(r"password\s*[:=]?\s*\S+", re.I),
        re.compile(r"api[_\s]?key\s*[:=]", re.I),
    ]

    def __init__(self):
        self.pii_detector = PIIDetector()

    def validate(self, output: str) -> Tuple[str, List[str]]:
        warnings: List[str] = []
        pii_found = self.pii_detector.detect(output)
        if pii_found:
            output = self.pii_detector.mask(output)
            warnings.append(f"PII masked in output: {list(pii_found.keys())}")

        for pattern in self.HARMFUL_PATTERNS:
            if pattern.search(output):
                output = "[RESPONSE BLOCKED]"
                warnings.append(f"Blocked harmful pattern: {pattern.pattern}")
                break
        return output, warnings
class SecurityPipeline:
    def __init__(
        self,
        fuzzy_threshold: int = FUZZY_THRESHOLD,
    ):
        self.injection_detector = InjectionDetector(fuzzy_threshold=fuzzy_threshold)
        self.sanitizer = InputSanitizer(injection_detector=self.injection_detector)
        self.pii_detector = PIIDetector()
        self.output_validator = OutputValidator()

    def check_input(self, text: str) -> Tuple[bool, str, List[str]]:
        notes: List[str] = []
        is_safe, reason = self.sanitizer.check(text)
        if not is_safe:
            return False, "", [reason]

        cleaned = self.sanitizer.clean(text)
        pii_found = self.pii_detector.detect(cleaned)
        if pii_found:
            cleaned = self.pii_detector.mask(cleaned)
            notes.append(f"Input PII masked: {list(pii_found.keys())}")

        return True, cleaned, notes

    def check_output(self, text: str) -> Tuple[str, List[str]]:
        return self.output_validator.validate(text)


    def scan_docs_for_pii(self, docs: List[Dict[str, Any]]) -> Dict[str, Dict[str, List[str]]]:
        found: Dict[str, Dict[str, List[str]]] = {}
        for d in docs:
            text = d.get("text", "")
            hits = self.pii_detector.detect(text)
            if hits:
                found[d.get("id")] = hits
        return found
