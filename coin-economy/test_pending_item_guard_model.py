import itertools
import unittest
from uuid import UUID

from pending_item_guard_model import Decision, Observation, State, evaluate

PAYER = UUID('00000000-0000-4000-8000-000000000001')
OTHER = UUID('00000000-0000-4000-8000-000000000002')
SOURCES = frozenset({'claim-teleports', 'teleports', 'guilds', 'skill-xp',
                     'generator-upgrades', 'common-goals'})


def empty():
    return {source: Observation(State.NO_PENDING) for source in SOURCES}


def decide(observations, player=PAYER, coordinated=True, expected=SOURCES):
    return evaluate(expected, observations, coordinated_snapshot=coordinated, player=player)


class PendingItemGuardModelTest(unittest.TestCase):
    def test_each_known_source_blocks_its_item_payer_including_bank_only_namespaces(self):
        # Bank-only policy for new transactions does not rule out historical item tender.
        for source in SOURCES:
            with self.subTest(source=source):
                observed = empty()
                observed[source] = Observation(State.ITEM_PENDING, PAYER)
                self.assertEqual(Decision.BLOCK_PAYER, decide(observed))
                self.assertEqual(Decision.NO_LOCAL_ITEM_BLOCK_OBSERVED, decide(observed, OTHER))

    def test_unknown_or_missing_evidence_overrides_all_known_payers(self):
        for source in SOURCES:
            with self.subTest(source=source):
                observed=empty(); observed[source]=Observation(State.UNKNOWN)
                self.assertEqual(Decision.BLOCK_ALL, decide(observed))
                observed=empty(); del observed[source]
                self.assertEqual(Decision.BLOCK_ALL, decide(observed, OTHER))
        observed=empty(); observed['unknown-source']=Observation(State.NO_PENDING)
        self.assertEqual(Decision.BLOCK_ALL, decide(observed))

    def test_stale_or_untrusted_snapshot_is_not_a_clear(self):
        for value in (False, None, 1, 'yes'):
            self.assertEqual(Decision.BLOCK_ALL, decide(empty(), coordinated=value))
        self.assertEqual(Decision.BLOCK_ALL, decide({}, expected=frozenset()))
        self.assertEqual(Decision.BLOCK_ALL, decide(empty(), player=None))
        self.assertEqual(Decision.BLOCK_ALL, decide(empty(), player=str(PAYER)))

    def test_ambiguous_or_invalid_observations_are_never_cleared(self):
        for value in (None, 'no_pending', Observation('no_pending'),
                      Observation(State.ITEM_PENDING), Observation(State.ITEM_PENDING, str(PAYER)),
                      Observation(State.NO_PENDING, PAYER), Observation(State.BANK_ONLY_PENDING, PAYER)):
            observed=empty(); observed['common-goals']=value
            self.assertEqual(Decision.BLOCK_ALL, decide(observed))

    def test_multiple_payers_and_unrelated_financial_pending(self):
        observed=empty()
        observed['skill-xp']=Observation(State.ITEM_PENDING, PAYER)
        observed['common-goals']=Observation(State.ITEM_PENDING, OTHER)
        observed['generator-upgrades']=Observation(State.BANK_ONLY_PENDING)
        self.assertEqual(Decision.BLOCK_PAYER, decide(observed, PAYER))
        self.assertEqual(Decision.BLOCK_PAYER, decide(observed, OTHER))
        self.assertEqual(Decision.NO_LOCAL_ITEM_BLOCK_OBSERVED, decide(observed, UUID(int=3)))

    def test_small_state_matrix_and_permutation_independence(self):
        cases=[Observation(State.UNKNOWN), Observation(State.NO_PENDING),
               Observation(State.BANK_ONLY_PENDING), Observation(State.ITEM_PENDING,PAYER),
               Observation(State.ITEM_PENDING,OTHER)]
        names=frozenset({'a','b','c'})
        for combo in itertools.product(cases, repeat=3):
            entries=list(zip(('a','b','c'),combo))
            expected=(Decision.BLOCK_ALL if any(x.state is State.UNKNOWN for x in combo)
                      else Decision.BLOCK_PAYER if Observation(State.ITEM_PENDING,PAYER) in combo
                      else Decision.NO_LOCAL_ITEM_BLOCK_OBSERVED)
            for perm in (entries, list(reversed(entries))):
                self.assertEqual(expected, decide(dict(perm), expected=names))


if __name__ == '__main__':
    unittest.main()
