#!/usr/bin/env python3
"""Summarize host bulk request gaps from usbmon text fields 1 through 6."""

import collections
import json
import sys


class Endpoint:
    def __init__(self):
        self.pending = set()
        self.first = None
        self.last = None
        self.gap_since = None
        self.gap_us = 0
        self.completed = 0
        self.bytes = 0
        self.zero_completions = 0
        self.max_pending = 0

    def event(self, urb, timestamp, kind, status, size):
        if kind == "S":
            if self.first is None:
                self.first = timestamp
            if self.gap_since is not None:
                self.gap_us += timestamp - self.gap_since
                self.gap_since = None
            self.last = timestamp
            self.pending.add(urb)
            self.max_pending = max(self.max_pending, len(self.pending))
        elif kind in ("C", "E") and urb in self.pending:
            self.pending.remove(urb)
            self.last = timestamp
            if not self.pending:
                self.gap_since = timestamp
            if kind == "C" and status == "0":
                self.completed += 1
                self.bytes += size
                self.zero_completions += size == 0

    def summary(self):
        span = self.last - self.first
        return dict(span_us=span, host_queue_empty_us=self.gap_us,
                    successful_completions=self.completed, bytes=self.bytes,
                    zero_completions=self.zero_completions, max_pending=self.max_pending)


def main():
    endpoints = collections.defaultdict(Endpoint)
    for line in sys.stdin:
        urb, timestamp, kind, endpoint, status, size, *_ = line.split()
        endpoints[endpoint].event(urb, int(timestamp), kind, status, int(size))
    print(json.dumps({key: ep.summary() for key, ep in endpoints.items()
                      if ep.first is not None and ep.last is not None}, indent=2))


if __name__ == "__main__":
    main()
