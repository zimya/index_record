package io.objectbox;

import com.melonhu.indexrecord.data.model.UniversalRecord;
import com.melonhu.indexrecord.data.model.UniversalRecord_;

/** Write an old-format row with no changeId slot. The generated current cursor always writes it. */
public final class LegacyRecordFixture {
    private LegacyRecordFixture() {}

    public static long insert(Box<UniversalRecord> box) {
        return Cursor.collect400000(InternalAccess.getActiveTxCursorHandle(box), 0,
                Cursor.PUT_FLAG_FIRST | Cursor.PUT_FLAG_COMPLETE,
                UniversalRecord_.platform.id, "demo", UniversalRecord_.recordType.id, "post",
                UniversalRecord_.platformId.id, "demo_legacy", UniversalRecord_.title.id, "legacy");
    }
}
