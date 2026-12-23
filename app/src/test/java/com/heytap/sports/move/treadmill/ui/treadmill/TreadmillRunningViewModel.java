package com.heytap.sports.move.treadmill.ui.treadmill;

import com.heytap.databaseengine.model.OneTimeSport;
import com.heytap.databaseengine.model.SportDataDetail;
import com.heytap.sports.move.treadmill.manager.RunData;

public class TreadmillRunningViewModel {
    public SessionHolderStub holder;

    public static class RunDataMgrStub {
        public static SportDataDetail xDetail(RunData data) {
            return null;
        }

        public static OneTimeSport xSport(RunData data) {
            return null;
        }
    }

    public static class SessionHolderStub {
        public RunDataMgrStub mgr;

        public void update(RunData data) {
        }
    }
}
