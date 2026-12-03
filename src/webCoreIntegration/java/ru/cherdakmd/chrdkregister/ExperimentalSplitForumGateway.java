package ru.cherdakmd.chrdkregister;

import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** Test-only split authorization; not a production API or external rollback fence. */
public interface ExperimentalSplitForumGateway extends CoreWebGateway {
    interface Prepared { }
    /** Runs outside Core/session locks; may read storage. */
    Prepared prepareForForum(Evidence evidence,Principal principal);
    /** Runs under the Core fence; single-use and strictly in-memory. */
    boolean reserveForForum(Prepared prepared,Principal principal);
}
