#!/usr/bin/perl
# Revert one piece of the chained-order routing fee in LD2_SettlementLogic in place.
#
# Usage: perl routing-fee.pl <repoRoot> <id>[+<id>...]
#
# Each replacement must occur exactly once in its file, or nothing is written. Line endings are
# normalized to LF on write.
use strict; use warnings;

my ($root, $ids) = @ARGV;
die "usage: routing-fee.pl <repoRoot> <id>[+<id>...]\n" unless $root && $ids;

my $logic = 'lithos-lib/src/main/resources/lithosdex/LD2_SettlementLogic.ergo';

# id => [exact text, replacement, what it reverts]
my %reverts = (
  'W-allLegs' => ["val weight = if (totalMoved > 0) routedBps * movedOf(pl) * 10000 / totalMoved else big0",
    "val weight = if (v2Moved > 0) routedBps * movedOf(pl) * 10000 / v2Moved else big0",
    'a weight is taken over the X every leg moved'],
  'F-negative' => ["      if (fraction > 0L) sum + fraction else sum\n", "      sum + fraction\n",
    "a negative recorded fraction does not offset another hop's"],
  'F-divisor' => ["val meanV2     = if (routedSum > 0) totalWeight / routedSum else big0",
    "val meanV2     = totalWeight / routedSum", 'a route crossed at every hop has no V2 share to divide'],
  'S-high' => ["if (meanV2 > 10000) 10000L.toBigInt else if (meanV2 > 0) meanV2 else big0",
    "if (meanV2 > 0) meanV2 else big0", 'the V2 share stops at 10,000'],
  'S-low' => ["if (meanV2 > 10000) 10000L.toBigInt else if (meanV2 > 0) meanV2 else big0",
    "if (meanV2 > 10000) 10000L.toBigInt else meanV2", 'the V2 share stops at 0'],
  'G-holdback' => ["val routedOut  = (cOwed + vHeld + vAdvanced)", "val routedOut  = (cOwed + vAdvanced)",
    'holdbacks count toward the routed output'],
  'G-advances' => ["val routedOut  = (cOwed + vHeld + vAdvanced)", "val routedOut  = (cOwed + vHeld)",
    'advances count toward the routed output'],
  'G-fraction' => [" * routedSum / (hops.toBigInt * 10000)\n", "\n", 'only the routed fraction of the output is charged'],
  'R-legacy' => ["v2Share * (params(17) - params(16)) + params(16) * 10000L", "v2Share * (params(17) - params(16))",
    'the fee starts at parameter 16'],
  'R-v2' => ["v2Share * (params(17) - params(16)) + params(16) * 10000L", "v2Share * 0L + params(16) * 10000L",
    'the fee rises to parameter 17 with the V2 share'],
  'L-slope' => ["routingFee * (v2Share + 53000) / 126000", "routingFee * 53000 / 126000",
    "the LPs' part rises to a half"],
  'L-floor' => ["if (lpMost < 0) big0 else if (lpPart < lpMost) lpPart else lpMost", "lpPart",
    "the rollup's parameter 16 rate comes before the LPs"],
  'L-part' => ["if (lpMost < 0) big0 else if (lpPart < lpMost) lpPart else lpMost", "if (lpMost < 0) big0 else lpMost",
    "the LPs' part stops at its line above that rate"],
  'L-reversed' => ["if (lpMost < 0) big0 else if (lpPart < lpMost) lpPart else lpMost",
    "if (lpPart < lpMost) lpPart else lpMost", 'a fee under parameter 16 is the most the rollup gets'],
  'T-rollup' => ["val rollShare  = routingFee - lpShareAll", "val rollShare  = big0", "the rollup gets the rest of the fee"],
  'C-rollupAdvance' => ["if (rollShare > vRollAdv) rollShare - vRollAdv else big0", "if (rollShare > 0) rollShare else big0",
    "the rollup's advances count toward its share"],
  'D-maxDrop' => ["      finalNet * 10000L >= directRef * (10000L - cTerms(2))\n", "      true\n",
    "the payout is held to the named direct venues' quote"],
);

for my $id (split /\+/, $ids) {
  my $r = $reverts{$id} or die "unknown id $id\n";
  my ($from, $to, $what) = @$r;
  my $path = "$root/$logic";
  open my $in, '<:raw', $path or die "cannot read $path\n";
  local $/; my $text = <$in>; close $in;
  $text =~ s/\r\n/\n/g;
  my $count = () = $text =~ /\Q$from\E/g;
  die "$id: expected one match, found $count\n" unless $count == 1;
  $text =~ s/\Q$from\E/$to/;
  open my $out, '>:raw', $path or die "cannot write $path\n";
  print $out $text; close $out;
  print "reverted $id: $what\n";
}
