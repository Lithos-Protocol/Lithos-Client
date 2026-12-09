#!/usr/bin/perl
# Revert one client fix of the LithosDex V2 second audit in place.
#
# Usage: perl client-reverts.pl <repoRoot> <id>
#
# Each replacement must occur exactly once in its file, or nothing is written. Line endings are
# normalized to LF on write.
use strict; use warnings;

my ($root, $id) = @ARGV;
die "usage: client-reverts.pl <repoRoot> <id>\n" unless $root && $id;

my $arb      = 'app/transactions/batching/lithosdex/LD2ArbSource.scala';
my $fees     = 'app/transactions/batching/lithosdex/LD2FeeCollection.scala';
my $chains   = 'lithos-lib/src/main/scala/lithosdex/v2/LD2Chains.scala';
my $planner  = 'lithos-lib/src/main/scala/lithosdex/v2/LD2ChainPlanner.scala';
my $settle   = 'lithos-lib/src/main/scala/lithosdex/v2/LD2Settlement.scala';

# id => [what it reverts, [file, exact text, replacement]...]
my %reverts = (
  'K4-everyHop' => ['rollback tracks only chains this block started at hop 0',
    [$arb, "                    openRoots += root\n", "                    if (c.hop == 0) openRoots += root\n"]],
  'K4-root' => ['a chain is tracked by its origin, which a box made at a later hop can copy',
    [$arb, "val root    = rootOf.remove(inputId).getOrElse(inputId)", "val root    = rootOf.remove(inputId).getOrElse(Hex.toHexString(c.origin))"]],
  'K6-window' => ['surplus boxes read in one window of 32, oldest first',
    [$arb, "LD2Chains.parseSurplus(_, scripts))\n", "LD2Chains.parseSurplus(_, scripts)).take(32)\n"]],
  'K6-height' => ['the surplus timeout summed in Int',
    [$chains, "height.toLong >= lastHopHeight.toLong + LD2Settlement.SurplusTimeoutBlocks", "height >= lastHopHeight + LD2Settlement.SurplusTimeoutBlocks"]],
  'K6-refuse' => ['a surplus box refused alone is offered again',
    [$arb, "                  refuse(\"chain surplus box\", alone.collect { case (s, None) => s.input.id.toString })\n", ""]],
  'K2-signs' => ['an attempt is kept without signing it',
    [$arb, "        .filter(signs(child, _))\n", ""]],
  'K5-rank' => ['undecided full-range pools are checked in scan order',
    [$arb, "val proven = provenOnly(ranked, deadline)", "val proven = provenOnly(candidates, deadline)"]],
  'K5-known' => ['a known verdict takes one of the checks',
    [$arb, "        case Some(proven) => proven\n", "        case Some(proven) if checks < MaxProvenanceChecks => checks += 1; proven\n        case Some(_) => false\n"]],
  'K7-groups' => ['no producer group of LD2_BuyLit boxes is tried alone',
    [$arb, "if (buyLits.isEmpty || firstTry.exists(_._3.nonEmpty) || lockedToY) firstTry", "if (true) firstTry"]],
  'K8-steps' => ['64 ternary steps, then every remaining split point',
    [$planner, "while (hi - lo > 4L && steps < MaxSplitSteps)", "while (hi - lo > 4L && steps < 64)"],
    [$planner, "while (d <= hi && d <= lo + 4L)", "while (d <= hi)"]],
  'K8-minLeg' => ['the least leg computed as amountIn times 100 in Long',
    [$planner, "(BigInt(amountIn) * MinSplitLegBps / 10000L).toLong", "amountIn * MinSplitLegBps / 10000L"]],
  'K9-feeKeep' => ['fee boxes holding a token are kept',
    [$fees, "confirmed(api, ctx, scripts.rollupFeeBox, _.tokens.isEmpty)", "confirmed(api, ctx, scripts.rollupFeeBox)"]],
  'K9-auctionKeep' => ['auctions on any schedule are kept',
    [$fees, "box => LD2FeeAuctions.parse(box, scripts).toOption.exists {", "box => true || LD2FeeAuctions.parse(box, scripts).toOption.exists {"]],
  'K9-paging' => ['fee boxes and auctions read one page from each end',
    [$fees, "offset < Batcher.MaxScannedPerTemplate)", "offset < utils.PagedScan.PageSize)"]],
  'K1-amounts' => ['hop records with a negative amount parse',
    [$settle, "      require(nums(2) > 0L && nums(3) >= 0L && nums(4) >= 0L,\n        s\"Hop record amounts must be nonnegative: in \${nums(2)}, out \${nums(3)}, rollup \${nums(4)}\")\n", ""]],
);

sub slurp { my $f = shift; local $/; open my $h, '<', $f or die "$f: $!"; my $s = <$h>; close $h; $s =~ s/\r\n/\n/g; $s }
sub spit  { my ($f, $s) = @_; open my $h, '>', $f or die "$f: $!"; binmode $h; print $h $s; close $h }

my $r = $reverts{$id} or die "unknown revert $id\n";
my ($what, @edits) = @$r;
my %src;
for my $e (@edits) {
  my ($file, $from, $to) = @$e;
  my $path = "$root/$file";
  $src{$path} //= slurp($path);
  my $count = () = $src{$path} =~ /\Q$from\E/g;
  die "$id: expected exactly 1 match in $file, found $count\n" unless $count == 1;
  $src{$path} =~ s/\Q$from\E/$to/;
}
spit($_, $src{$_}) for keys %src;
print "reverted $id: $what\n";
