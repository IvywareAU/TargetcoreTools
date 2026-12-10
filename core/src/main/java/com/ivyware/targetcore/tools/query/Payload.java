package com.ivyware.targetcore.tools.query;

import com.ivyware.targetcore.tools.index.Model.StructDef;
import java.util.List;

/**
 * What a message carries, gathered from three sources:
 * structs linked by comments, the field-group comments that name the message, and the record
 * fields its senders write and its handlers read.
 *
 * @param structs        payload structs linked to the message by comments
 * @param groupComments  comments in the field-constant header that name the message
 * @param sent           fields written by the message's send sites
 * @param read           fields read by the message's handlers
 * @param sendSites      number of send sites
 * @param sendSitesWithFields send sites whose payload record could be followed
 * @param sharedHandlers handlers that also serve other messages ({@code Cls::Fn (n messages)})
 */
public record Payload(List<LinkedStruct> structs, List<String> groupComments, List<FieldUse> sent,
                      List<FieldUse> read, int sendSites, int sendSitesWithFields,
                      List<String> sharedHandlers) {

    /** A struct linked to the message; {@code reply} when the comment says it is the reply's payload. */
    public record LinkedStruct(StructDef struct, boolean reply) {}

    /**
     * A record field used for this message.
     *
     * @param sites   number of sites (senders or handlers) that write or read it
     * @param mayOnly true when it is only read by handlers shared with other messages
     */
    public record FieldUse(String constName, String wireName, String type, String description,
                           int sites, boolean mayOnly) {}

    public boolean isEmpty() {
        return structs.isEmpty() && groupComments.isEmpty() && sent.isEmpty() && read.isEmpty();
    }
}
