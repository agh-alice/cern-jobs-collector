# Everything one builds, checks, releases or does in operation is a target here. The workflows call these targets and
# nothing else, so that a step can be repeated by hand exactly as it runs there. Longer steps are in scripts/.
#
# Settings are given on the command line: make test IMAGE=collector:mine. What changes something outside this directory
# says what it would do, and does it with CONFIRM=yes. `make` answers any failure with exit code 2.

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
# a checkout of datalake-v2 for chart-compare; without one, the commit that runs in production is fetched
DATALAKE ?=
# more arguments for pytest
ARGS ?=
# Not `?=`: a CONFIRM=yes that is left over in the environment does not count, only one on the command line.
CONFIRM :=
export IMAGE REPOSITORY VERSION CHART_REPOSITORY CONFIRM

CHART := charts/cern-jobs-collector
CHART_VERSION = $(shell sed -n 's/^version: //p' $(CHART)/Chart.yaml)
TOOLS := $(CURDIR)/build/bin
export PATH := $(TOOLS):$(PATH)
CHECK := build/check/bin
TEST := build/test/bin
SCRIPTS := $(wildcard scripts/*.sh tests/*.sh)
LONG := acceptance or off_switch or backlog

##@ General

.PHONY: help
help: ## This list
	@awk 'BEGIN {FS = ":.*## "; print "make TARGET [NAME=value ...]"} /^##@ / {printf "\n%s\n", substr($$0, 5)} /^[a-z][a-z-]*:.*## / {printf "  %-18s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

##@ Development

.PHONY: check
check: lint chart-lint chart-test chart-compare test-fast ## All that needs neither the image nor a database; under a minute. Run it before every commit

.PHONY: lint
lint: $(CHECK) $(TOOLS)/shellcheck ## Shell and Python: mistakes and form
	shellcheck -x -P scripts $(SCRIPTS)
	$(CHECK)/ruff check
	$(CHECK)/ruff format --check

.PHONY: fmt
fmt: $(CHECK) ## Put the Python files into their form
	$(CHECK)/ruff check --fix
	$(CHECK)/ruff format

.PHONY: test-fast
test-fast: $(CHECK) $(TOOLS)/helm $(TOOLS)/promtool ## The scripts, the alerts, and what has to agree with what; ARGS= goes to pytest
	$(CHECK)/python -m pytest --quiet --confcutdir tests/fast tests/fast $(ARGS)

.PHONY: build
build: ## Build the image IMAGE
	scripts/build.sh

.PHONY: test
test: $(TEST) $(TOOLS)/promtool ## Test IMAGE without any network, all but the long ones; 16 minutes. Linux only
	tests/image_starts.sh "$(IMAGE)"
	tests/collector_image_starts.sh "$(IMAGE)"
	PATH="$(CURDIR)/$(TEST):$$PATH" REQUIRE_PROMTOOL=1 tests/run.sh "$(IMAGE)" -v -s -k "not ($(LONG))" $(ARGS)

.PHONY: test-acceptance
test-acceptance: $(TEST) $(TOOLS)/promtool ## The long ones: a day with all its troubles, a million jobs waiting; 8 minutes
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

.PHONY: chart-compare
chart-compare: $(CHECK) $(TOOLS)/helm ## Compare it with what runs in production from datalake-v2, or with a checkout DATALAKE=
	scripts/chart-compare.sh $(DATALAKE)

.PHONY: chart-package
chart-package: $(TOOLS)/helm ## Pack the chart into build/
	helm package $(CHART) --destination build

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
