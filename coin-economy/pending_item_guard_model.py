"""Isolated decision model, NOT a live gate, file reader or migration approval.

All observations are supplied by the caller. Even the strongest result is only
that this model saw no local item-tender block in those supplied observations.
The caller cannot establish provenance, completeness, freshness or exclusivity
by setting a boolean. Do not feed real player data into this prototype.
"""
from dataclasses import dataclass
from enum import Enum
from uuid import UUID


class State(Enum):
    UNKNOWN = 'unknown'
    NO_PENDING = 'no_pending'
    BANK_ONLY_PENDING = 'bank_only_pending'
    ITEM_PENDING = 'item_pending'


class Decision(Enum):
    BLOCK_ALL = 'block_all'
    BLOCK_PAYER = 'block_payer'
    NO_LOCAL_ITEM_BLOCK_OBSERVED = 'no_local_item_block_observed'


@dataclass(frozen=True)
class Observation:
    state: State
    payer: UUID | None = None


def evaluate(expected_sources, observations, *, coordinated_snapshot, player):
    """Conservative hypothetical decision for a *single synthetic player*.

    No file/network access; deliberately no ALLOW state. Missing, additional or
    ambiguous source evidence blocks all. ITEM_PENDING blocks its owner even if
    bank and playerdata witness happen to match. BANK_ONLY_PENDING is not an
    item-tender block here, but can still require financial reconciliation.
    """
    if (coordinated_snapshot is not True or not isinstance(player, UUID)
            or not isinstance(expected_sources, (set, frozenset)) or not expected_sources
            or any(not isinstance(s, str) or not s for s in expected_sources)
            or not isinstance(observations, dict) or set(observations) != expected_sources):
        return Decision.BLOCK_ALL
    item_payers = set()
    for observation in observations.values():
        if not isinstance(observation, Observation) or not isinstance(observation.state, State):
            return Decision.BLOCK_ALL
        if observation.state is State.UNKNOWN:
            return Decision.BLOCK_ALL
        if observation.state is State.ITEM_PENDING:
            if not isinstance(observation.payer, UUID):
                return Decision.BLOCK_ALL
            item_payers.add(observation.payer)
        elif observation.payer is not None:
            # This model does not consume identity for the other states.
            return Decision.BLOCK_ALL
    return Decision.BLOCK_PAYER if player in item_payers else Decision.NO_LOCAL_ITEM_BLOCK_OBSERVED
