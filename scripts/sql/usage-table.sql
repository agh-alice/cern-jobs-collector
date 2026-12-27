-- Whether trace_usage is there. An installation from before it has none, and a question that names it would fail whole.
SELECT to_regclass('trace_usage') IS NOT NULL;
