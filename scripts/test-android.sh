#!/bin/bash
# Runs the Android parser, speed check and subscription info tests on a plain JVM (no SDK needed).
set -euo pipefail
export JAVA_TOOL_OPTIONS=
cd "$(dirname "$0")/.."
B=build/test
rm -rf $B && mkdir -p $B
javac -nowarn -encoding UTF-8 --release 8 -Xlint:-options -d $B \
  src/app/dash/{SubParser,Server,ServerSelection,WlDecision,Quality,Recovery,StartupProbes,Diagnosis,ConfigBuilder,Json,XrayJson,Speed,Fetch,SubRoutes,SubInfo,Sites}.java test/app/dash/{SubParserTest,ServerSelectionTest,WlDecisionTest,QualityTest,RecoveryTest,StartupProbesTest,DiagnosisTest,DnsFilterTest,SpeedTest,SubscriptionFetchTest,FetchTest,SubInfoTest,SitesTest}.java
java -cp $B app.dash.SubParserTest testdata/sub-cases.json
java -cp $B app.dash.ServerSelectionTest
java -cp $B app.dash.WlDecisionTest
java -cp $B app.dash.SpeedTest
java -cp $B app.dash.QualityTest
java -cp $B app.dash.RecoveryTest
java -cp $B app.dash.StartupProbesTest
java -cp $B app.dash.DiagnosisTest
java -cp $B app.dash.DnsFilterTest
cmp assets/rules/ads.srs windows/assets/rules/ads.srs
java -cp $B app.dash.FetchTest
java -cp $B app.dash.SubscriptionFetchTest
java -cp $B app.dash.SubInfoTest
java -cp $B app.dash.SitesTest
