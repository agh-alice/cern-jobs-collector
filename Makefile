# Everything one builds, checks, releases or does in operation is a target here. The workflows call these targets and
# nothing else, so that a step can be repeated by hand exactly as it runs there. Longer steps are in scripts/.
#
# Settings are given on the command line: make test IMAGE=collector:mine. What changes something outside this directory
# says what it would do, and does it with CONFIRM=yes. `make` answers any failure with exit code 2.
#
# The targets for operation need NAMESPACE=. They say which cluster they talk to, and those that change something want
# it named on the command line, too, with KUBECONFIG= or CONTEXT=. docs/operations/README.md

.DEFAULT_GOAL := help
SHELL := /usr/bin/env bash
.SHELLFLAGS := -euo pipefail -c
.NOTPARALLEL:

REGISTRY ?= ghcr.io/agh-alice
# the image that is built and tested here
IMAGE ?= cern-jobs-collector:local
# where it is pushed to, and under which tag
REPOSITORY ?= $(REGISTRY)/cern-jobs-collector
VERSION ?=
# where the chart is pushed to. Not beside the image: Helm adds the chart's name, which is the image's, too
CHART_REPOSITORY ?= oci://$(REGISTRY)/charts
# for chart-template, and more arguments for `helm template`
VALUES ?= $(CHART)/ci/production-values.yaml
# more arguments for pytest
ARGS ?=
# Not `?=`: a CONFIRM=yes that is left over in the environment does not count, only one on the command line.
CONFIRM :=
export IMAGE REPOSITORY VERSION CHART_REPOSITORY CONFIRM

# Operation. The names of the Deployments are found by the chart's labels; MLCLIENT=, COLLECTOR= and FETCHER= name others,
# and RELEASE= one of several releases.
NAMESPACE ?=
RELEASE ?=
MLCLIENT ?=
COLLECTOR ?=
FETCHER ?=
# The database is asked from the fetcher's pod. With DB_POD= from that one instead, and then DB_NAMESPACE=, DB_CONTAINER=
# and DB_NAME= may be needed, too.
DB_POD ?=
DB_NAMESPACE ?=
DB_CONTAINER ?=
DB_NAME ?=
DB_TIMEOUT ?= 120s
# As with CONFIRM: only on the command line. These names are too common to trust what the environment has under them.
CONTEXT :=
PART :=
TAIL :=
FOLLOW :=
MINIMUM :=
DAYS :=
FILE :=
SECRET :=
CERTIFICATE :=
KEY :=
PASSPHRASE_FILE :=
SINCE :=
UNTIL :=
JOB :=
TEXTS :=
MINUTES :=
DRY :=
RESOLUTION :=
SITE :=
# yes, if the cluster was named on the command line and not only inherited from the environment
CLUSTER_GIVEN := $(if $(or $(and $(filter command,$(origin KUBECONFIG)),$(KUBECONFIG)),$(and $(filter command,$(origin CONTEXT)),$(CONTEXT))),yes)
export KUBECONFIG CONTEXT CLUSTER_GIVEN NAMESPACE RELEASE MLCLIENT COLLECTOR FETCHER DB_POD DB_NAMESPACE DB_CONTAINER DB_NAME DB_TIMEOUT
export PART TAIL FOLLOW MINIMUM DAYS FILE SECRET CERTIFICATE KEY PASSPHRASE_FILE SINCE UNTIL RESOLUTION SITE JOB TEXTS MINUTES DRY

CHART := charts/cern-jobs-collector
CHART_VERSION = $(shell sed -n 's/^version: //p' $(CHART)/Chart.yaml)
TOOLS := $(CURDIR)/build/bin
export PATH := $(TOOLS):$(PATH)
CHECK := build/check/bin
TEST := build/test/bin
SCRIPTS := $(wildcard scripts/*.sh tests/*.sh)
LONG := acceptance or off_switch or backlog or MadeToHurt or cut_at_every_place or AcrossACut or test_text.py
# The fetcher when things go wrong, and what it says of its own work: a job of CI of their own, as `test` alone took too long
TROUBLES := test_troubles.py or test_two_fetchers.py or test_allowance.py or test_completeness.py or test_paths.py

##@ General

.PHONY: help
help: ## This list
	@awk 'BEGIN {FS = ":.*## "; print "make TARGET [NAME=value ...]"} /^##@ / {printf "\n%s\n", substr($$0, 5)} /^[a-z][a-z-]*:.*## / {printf "  %-18s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

##@ Development

.PHONY: check
check: lint secrets chart-lint chart-test test-fast ## All that needs neither the image nor a database; under a minute. Run it before every commit

.PHONY: lint
lint: $(CHECK) $(TOOLS)/shellcheck ## Shell and Python: mistakes and form
	shellcheck -x -P scripts $(SCRIPTS)
	$(CHECK)/ruff check
	$(CHECK)/ruff format --check

.PHONY: secrets
secrets: $(TOOLS)/gitleaks ## Has a key or a password got into Git? The whole history: the repository is public
	scripts/secrets.sh

.PHONY: fmt
fmt: $(CHECK) ## Put the Python files into their form
	$(CHECK)/ruff check --fix
	$(CHECK)/ruff format

.PHONY: test-fast
test-fast: $(CHECK) $(TOOLS)/helm $(TOOLS)/promtool $(TOOLS)/gitleaks ## The scripts, the alerts, and what has to agree with what; ARGS= goes to pytest
	$(CHECK)/python -m pytest --quiet --confcutdir tests/fast tests/fast $(ARGS)

.PHONY: build
build: ## Build the image IMAGE, and the collector's own, IMAGE-collector
	scripts/build.sh

.PHONY: test
test: $(TEST) $(TOOLS)/promtool ## The fetcher's tests against IMAGE, without any network, all but the long ones and the troubles; 20 minutes. Linux only
	tests/image_starts.sh "$(IMAGE)"
	PATH="$(CURDIR)/$(TEST):$$PATH" REQUIRE_PROMTOOL=1 tests/run.sh "$(IMAGE)" -v -s -k "not (test_collector_ or $(LONG) or $(TROUBLES))" $(ARGS)

.PHONY: test-troubles
test-troubles: $(TEST) $(TOOLS)/promtool ## The fetcher when things go wrong: failures, two at once, the allowance, how complete; 20 minutes
	PATH="$(CURDIR)/$(TEST):$$PATH" REQUIRE_PROMTOOL=1 tests/run.sh "$(IMAGE)" -v -s -k "($(TROUBLES)) and not ($(LONG))" $(ARGS)

.PHONY: test-collector
test-collector: $(TEST) $(TOOLS)/promtool ## The new collector's tests against its own image, IMAGE-collector; IMAGE compiles them
	tests/collector_image_starts.sh "$(IMAGE)-collector"
	PATH="$(CURDIR)/$(TEST):$$PATH" REQUIRE_PROMTOOL=1 JDK_IMAGE="$(IMAGE)" tests/run.sh "$(IMAGE)-collector" -v -s -k "test_collector_" $(ARGS)

.PHONY: test-acceptance
test-acceptance: $(TEST) $(TOOLS)/promtool ## The long ones: a day with all its troubles, a million jobs waiting, the texts of the traces; 25 minutes
	PATH="$(CURDIR)/$(TEST):$$PATH" REQUIRE_PROMTOOL=1 tests/run.sh "$(IMAGE)" -v -s -k "$(LONG)" $(ARGS)

.PHONY: lock
lock: ## Write the requirement files with their hashes anew, after a change of a requirements.in (needs uv)
	uv pip compile --quiet --generate-hashes --universal --python-version 3.14 --no-header tests/requirements.in -o tests/requirements.txt
	uv pip compile --quiet --generate-hashes --universal --python-version 3.14 --no-header tests/fast/requirements.in -o tests/fast/requirements.txt

.PHONY: clean
clean: ## Remove build/: the tools, the Python packages, whatever was built
	rm -rf build

##@ Chart

.PHONY: chart-lint
chart-lint: $(CHECK) $(TOOLS)/ct $(TOOLS)/helm $(TOOLS)/kubeconform ## Would Helm and Kubernetes take the chart?
	PATH="$(CURDIR)/$(CHECK):$$PATH" scripts/chart-lint.sh $(CHART)

.PHONY: chart-template
chart-template: $(TOOLS)/helm ## Print what the chart renders with VALUES=; ARGS= goes to helm
	helm template ours $(CHART) --namespace jobs --values "$(VALUES)" $(ARGS)

.PHONY: chart-test
chart-test: $(TOOLS)/helm-unittest ## The unit tests of the chart
	helm-unittest --strict $(CHART)

.PHONY: chart-package
chart-package: $(TOOLS)/helm ## Pack the chart into build/
	helm package $(CHART) --destination build

.PHONY: image-scan
image-scan: $(TOOLS)/trivy ## Size and known vulnerabilities of IMAGE and of IMAGE-collector; no gate
	scripts/image-scan.sh "$(IMAGE)" "$(IMAGE)-collector"

##@ Release

.PHONY: push
push: ## Push IMAGE as REPOSITORY:VERSION and print its digest; CONFIRM=yes
	scripts/push.sh

.PHONY: chart-push
chart-push: $(TOOLS)/helm ## Push the packed chart into CHART_REPOSITORY; CONFIRM=yes
	scripts/chart-push.sh "build/cern-jobs-collector-$(CHART_VERSION).tgz"

.PHONY: release
release: $(TOOLS)/helm ## Build and push image and chart as VERSION, and tag the commit; CONFIRM=yes
	scripts/release.sh

.PHONY: image-public
image-public: ## Can anybody fetch REPOSITORY:VERSION without a login? A new package is private
	scripts/image-public.sh "$(REPOSITORY):$(VERSION)"

.PHONY: chart-public
chart-public: $(TOOLS)/helm ## Can anybody fetch the chart, VERSION=, without a login?
	scripts/chart-public.sh "$(CHART_REPOSITORY)/cern-jobs-collector" "$(VERSION)"

##@ Operation, only looking: NAMESPACE=, and KUBECONFIG= or CONTEXT=

.PHONY: status
status: ## Do they work? Pods, the newest rows, the fetcher's speed; fails if something is not well
	@scripts/status.sh

.PHONY: verify
verify: ## Are the jobs complete? The last hour's, by the database; fails below MINIMUM=95 percent
	@scripts/verify.sh

.PHONY: traces-out-of-date
traces-out-of-date: ## The numbers of the jobs whose trace may be of an earlier run, one a line
	@scripts/traces-out-of-date.sh

.PHONY: counts
counts: ## CERN's counts of jobs by site as CSV: SINCE=, UNTIL=, RESOLUTION=2m, 1h or 1d, SITE= ('*' for all)
	@scripts/counts.sh

.PHONY: trace-text
trace-text: ## The text of JOB='s trace as trace_text has it, unpacked
	@scripts/trace-text.sh

.PHONY: logs
logs: ## The log of PART=mlclient, collector or fetcher; TAIL=50, FOLLOW=yes
	@scripts/logs.sh

.PHONY: metrics
metrics: ## What Prometheus gets from PART=fetcher or collector
	@scripts/metrics.sh

.PHONY: certificate
certificate: ## How many days the Grid certificate is valid; fails below DAYS=30. With FILE=, a file
	@scripts/certificate.sh

##@ Operation, changing something: the cluster on the command line, and CONFIRM=yes

.PHONY: fetcher-stop
fetcher-stop: ## At once no question to CERN any more
	@scripts/brake.sh stop

.PHONY: fetcher-go
fetcher-go: ## Let it ask again
	@scripts/brake.sh go

.PHONY: fetcher-restart
fetcher-restart: ## Restart the fetcher: after a new certificate or password
	@scripts/restart.sh fetcher

.PHONY: mlclient-restart
mlclient-restart: ## Restart MLClient: after a new certificate or password
	@scripts/restart.sh mlclient

.PHONY: collector-restart
collector-restart: ## Restart the new collector, one pod after the other: after a new password
	@scripts/restart.sh collector

.PHONY: trace-text-dictionary
trace-text-dictionary: ## A new dictionary for trace_text, made of the texts the fetcher reads now: TEXTS=2000, MINUTES=30, DRY=1
	@scripts/trace-text-dictionary.sh

.PHONY: certificate-renew
certificate-renew: ## Put CERTIFICATE=, KEY= and PASSPHRASE_FILE= (all files) into SECRET=, if they belong together
	@scripts/certificate-renew.sh

# Tools and packages, fetched when they are missing or their list has changed

$(TOOLS)/%: scripts/tools.sh
	scripts/tools.sh $*

$(CHECK): tests/fast/requirements.txt
$(TEST): tests/requirements.txt
$(CHECK) $(TEST):
	rm -rf $(@D)
	python3 -m venv $(@D)
	$@/python -m pip install --quiet --disable-pip-version-check --require-hashes -r $<
	touch $@
