#!/usr/bin/perl
# Revert named conjuncts of LD2_SettlementLogic.ergo, LD2_ChainOrder.ergo and LD2_Settlement.ergo in place.
#
# Usage: perl mutations.pl <contractDir> <id>[+<id>...]
#
# Each id replaces one exact text, which must occur exactly once in its contract, or nothing is
# written. Line endings are normalized to LF on write.
use strict; use warnings;

my ($dir, $ids) = @ARGV;
die "usage: mutations.pl <contractDir> <id>[+<id>...]\n" unless $dir && $ids;

my %files = (logic => "$dir/LD2_SettlementLogic.ergo", chain => "$dir/LD2_ChainOrder.ergo", guard => "$dir/LD2_Settlement.ergo");

# id => [contract, exact text, replacement, what it reverts]
my %mutations = (
  'L-succOk' => ['logic', "val succOk  =\n      keptAt.size == 0 || (", "val succOk  = true || (",
    'a surplus box that keeps shares has its successor'],
  'L-offPairAuction' => ['logic', "(onPairSale || rollIn(onSale._1) > 0) &&", "true &&",
    'an off-pair auction only for a token the rollup is owed'],
  'L-paidBack' => ['logic', "      paidBack &&\n", "      true &&\n",
    'the chain is paid back its excess in kind'],
  'L-named' => ['logic', "named.forall { (namedVenue: Coll[Byte]) => namedIn.exists { (listedVenue: Coll[Byte]) => idOf(listedVenue) == namedVenue } } &&", "true &&",
    'every venue a chain names is listed'],
  'L-surplusIds' => ['logic', "surplusOut.getReg[Coll[Coll[Byte]]](if (surplusMade) 4 else 10).getOrElse(Coll[Coll[Byte]]()) ==\n          undelivered.map { (due: (Coll[Byte], (Coll[Byte], BigInt))) => due._1 } &&", "true &&",
    'a new surplus box lists the pools still owed'],
  'L-ergPaid' => ['logic', "ergPaid >= rollupExecErg + (if (tokenX == CONST_ERG_ID) rollX else big0) + rollIn(CONST_ERG_ID) &&", "true &&",
    'the rollup fee box holds at least the ERG it is owed'],
  'L-rollOwed' => ['logic', "rollOwed >= 0 &&\n      feeTier(cTerms)", "feeTier(cTerms)",
    'a chain never owes the rollup less than nothing'],
  'L-auctions' => ['logic', "(tokenX == CONST_ERG_ID || auctioned(tokenX) >= rollX + rollIn(tokenX)) &&\n    auctioned(tokenY) >= rollY + rollIn(tokenY) &&", "true &&",
    'the rollup auctions hold every token it is owed'],
  'L-maxDrop' => ['logic', "paidBack &&\n      finalNet * 10000L >= directRef * (10000L - cTerms(2))", "paidBack",
    'the last hop meets maxDropBps against the direct quote'],
  'L-holdsShares' => ['logic', "holdsShares((surplusOut, undeliveredShares ++ Coll((lastId, rollOwed.toLong))))", "true",
    'a new surplus box holds every share it lists'],
  'L-sSigned' => ['logic', "val sSigned = sRoll._2 >= 0L && sOwed.forall { (signedShare: (Coll[Byte], Long)) => signedShare._2 >= 0L }", "val sSigned = true",
    'a spent surplus box carries no negative share'],
  'L-distinctSurplus' => ['logic', "made.indices.forall { (ma: Int) => made.indices.forall { (mb: Int) => ma == mb || made(ma) != made(mb) } }", "true",
    'surplus boxes made in one batch are distinct outputs'],
  'L-hopRecord' => ['logic', "      hopOut >= cOwed &&\n      nextState._2._2._1 == records ++ Coll(recordHead ++ Coll(hopOut.toLong, hopRoll.toLong, hopOut.toLong - nextFwd) ++ poolNums) &&\n", "",
    "a hop's continuation records what it bought and held back"],
  'L-initChain' => ['logic', "inputHash != CONST_STREAM_HASH && inputHash != CONST_CHAIN_HASH &&", "inputHash != CONST_STREAM_HASH &&",
    'initialization spends no chain'],
  'L-initSurplus' => ['logic', "inputHash != CONST_SURPLUS_HASH && inputHash != CONST_FEE_BOX_HASH", "inputHash != CONST_FEE_BOX_HASH",
    'initialization spends no surplus box'],
  'L-initHeight' => ['logic', "    lastState._1 != HEIGHT &&\n", "",
    "initialization runs only as the block's first spend"],
  'L-batchHeight' => ['logic', "    lastState._1 == HEIGHT &&\n", "",
    "a batch runs only after the block's first spend"],
  'L-plainRefuses' => ['logic', "    spentHash != CONST_CHAIN_HASH && spentHash != CONST_SURPLUS_HASH\n", "    true\n",
    'the plain op refuses chained orders and surplus boxes'],
  'L-plainDeposit' => ['logic', "    val depositOnly = false\n",
    "    val legTerms  = CONTEXT.getVarFromInput[Coll[Long]](leg._2._1.toShort, 4.toByte).getOrElse(Coll(0L, -1L, -1L))\n    val depositOnly = legKind < 2 && legTerms.getOrElse(1, -1L) == 0L && legTerms.getOrElse(2, -1L) == 0L\n",
    'the plain op lists no deposit-only leg off its pair'],
  'G-opKnown' => ['guard', "      opKnown &&\n", "",
    'the guard runs only ops 0 to 2, never the pending change hash'],
  'C-distinctPath' => ['chain', "hops >= 2 && hops <= 4 &&\n      distinct &&", "hops >= 2 && hops <= 4 &&",
    'a path lists distinct assets'],
  'C-exactHoldings' => ['chain', "if (exact) box.value - ergHeld else -1L", "box.value - ergHeld",
    'a chain box holds exactly its path amounts'],
  'C-exitCancel' => ['chain', "SELF.R8[SigmaProp].get &&\n    sigmaProp(exitFeePaid || SELF.R6[Coll[Long]].getOrElse(Coll[Long]()).getOrElse(6, 0L) == 0L)", "SELF.R8[SigmaProp].get",
    'a cancel past hop 0 pays the exit fee'],
  'C-exitAmount' => ['chain', "      feeOut.value >= CONST_EXIT_FEE &&\n", "",
    'the exit fee box holds at least CONST_EXIT_FEE'],
  'C-exitTag' => ['chain', "feeOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id", "true",
    "the exit fee box is tagged with the leaving box's ID"],
  'C-exitTokens' => ['chain', "      feeOut.tokens.size == 0 &&\n", "",
    'the exit fee box holds no token'],
  'C-exitExpiry' => ['chain', "      payout.tokens == SELF.tokens &&\n      (hop == 0 || exitFeePaid)", "      payout.tokens == SELF.tokens",
    'an expiry past hop 0 pays the exit fee'],
);

sub slurp { my $f = shift; local $/; open my $h, '<', $f or die "$f: $!"; my $s = <$h>; close $h; $s =~ s/\r\n/\n/g; $s }
sub spit  { my ($f, $s) = @_; open my $h, '>', $f or die "$f: $!"; binmode $h; print $h $s; close $h }

my %src = map { $_ => slurp($files{$_}) } keys %files;
for my $id (split /\+/, $ids) {
  my $m = $mutations{$id} or die "unknown mutation $id\n";
  my ($which, $from, $to, $what) = @$m;
  my $count = () = $src{$which} =~ /\Q$from\E/g;
  die "$id: expected exactly 1 match in $which, found $count\n" unless $count == 1;
  $src{$which} =~ s/\Q$from\E/$to/;
  print "reverted $id: $what\n";
}
spit($files{$_}, $src{$_}) for keys %files;
