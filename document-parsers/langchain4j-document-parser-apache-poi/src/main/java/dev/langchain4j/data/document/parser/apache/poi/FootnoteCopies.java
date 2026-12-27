package dev.langchain4j.data.document.parser.apache.poi;

import static javax.xml.stream.XMLStreamConstants.CDATA;
import static javax.xml.stream.XMLStreamConstants.CHARACTERS;
import static javax.xml.stream.XMLStreamConstants.END_ELEMENT;
import static javax.xml.stream.XMLStreamConstants.SPACE;
import static javax.xml.stream.XMLStreamConstants.START_ELEMENT;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.poi.util.XMLHelper;
import org.jspecify.annotations.Nullable;

/**
 * Adds up the text that Apache POI copies from the footnotes and endnotes of a docx into each paragraph
 * that refers to them, while it loads the document.
 * A footnote that refers to a footnote that Apache POI loaded before it also gets a copy of its text,
 * so the copies can grow much faster than the document itself.
 * <p>
 * The count is an upper bound: it does not need to know in which order Apache POI loads the parts of the document.
 */
final class FootnoteCopies {

    private static final String WORDPROCESSING_NAMESPACE =
            "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    // Apache POI writes " [id: " and "] " around each copy, or a longer text when the note does not exist
    private static final long CHARACTERS_AROUND_COPY = 64;

    private final XMLInputFactory xmlInputFactory = XMLHelper.newXMLInputFactory();
    private final long limit;
    private final List<Part> parts = new ArrayList<>();
    private final Map<Reference, Long> referencesOutsideNotes = new HashMap<>();

    /**
     * @param limit the counting stops at {@code limit + 1}, so that the numbers do not overflow
     */
    FootnoteCopies(long limit) {
        this.limit = limit;
    }

    /**
     * Reads one part of the package. Parts that are not wordprocessing XML are skipped.
     */
    void addPart(InputStream part) throws IOException {
        BufferedInputStream bufferedPart = new BufferedInputStream(part);
        if (!mayBeXml(bufferedPart)) {
            return; // for example an image; the XML reader of the JDK would print an error for it
        }
        XMLStreamReader reader;
        try {
            reader = xmlInputFactory.createXMLStreamReader(bufferedPart);
        } catch (XMLStreamException e) {
            return; // not XML, for example an image
        }
        boolean wordprocessingPart = false;
        try {
            Part notesPart = null;
            Note note = null;
            int depth = 0;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == START_ELEMENT) {
                    depth++;
                    boolean wordprocessingElement = WORDPROCESSING_NAMESPACE.equals(reader.getNamespaceURI());
                    String name = reader.getLocalName();
                    if (depth == 1) {
                        if (!wordprocessingElement) {
                            return;
                        }
                        wordprocessingPart = true;
                        if (name.equals("footnotes") || name.equals("endnotes")) {
                            notesPart = new Part(name.equals("endnotes"));
                            parts.add(notesPart);
                        }
                    } else if (depth == 2
                            && notesPart != null
                            && wordprocessingElement
                            && name.equals(notesPart.endnotes ? "endnote" : "footnote")) {
                        note = new Note(id(reader));
                        notesPart.notes.add(note);
                    } else {
                        if (note != null) {
                            note.characters++;
                        }
                        if (wordprocessingElement
                                && (name.equals("footnoteReference") || name.equals("endnoteReference"))) {
                            Reference reference = new Reference(name.equals("endnoteReference"), referencedId(reader));
                            Map<Reference, Long> references =
                                    note != null ? note.references : referencesOutsideNotes;
                            references.merge(reference, 1L, Long::sum);
                        }
                    }
                } else if (event == END_ELEMENT) {
                    if (depth == 2) {
                        note = null;
                    }
                    depth--;
                } else if ((event == CHARACTERS || event == CDATA || event == SPACE) && note != null) {
                    note.characters += reader.getTextLength();
                }
            }
        } catch (XMLStreamException e) {
            if (wordprocessingPart) {
                throw new IOException("The document has an XML part that cannot be read", e);
            }
        } finally {
            try {
                reader.close();
            } catch (XMLStreamException ignored) {
                // the part is read to the end anyway
            }
        }
    }

    private static boolean mayBeXml(BufferedInputStream part) throws IOException {
        part.mark(2);
        int first = part.read();
        int second = part.read();
        part.reset();
        return first == '<'
                || first == ' '
                || first == '\t'
                || first == '\r'
                || first == '\n'
                || first == 0x00 // UTF-16 or UTF-32
                || (first == 0xEF && second == 0xBB) // UTF-8 with a byte order mark
                || (first == 0xFE && second == 0xFF) // UTF-16 with a byte order mark
                || (first == 0xFF && second == 0xFE) // UTF-16 with a byte order mark
                || (first == 0x4C && second == 0x6F); // EBCDIC
    }

    /**
     * @return the number of characters that Apache POI copies from footnotes and endnotes, or {@code limit + 1}
     * if they are more than the limit
     */
    long characters() {
        // Apache POI loads the footnotes and the endnotes one after the other, in an order that is not known here.
        // The first round resolves only references to notes of the same kind, the second round also references to
        // notes of the other kind, with the sizes of the first round. This is at least what Apache POI copies.
        resolve(null);
        Map<Reference, Long> largestNotesOfFirstRound = largestNotes();
        resolve(largestNotesOfFirstRound);
        Map<Reference, Long> largestNotes = largestNotes();

        long characters = 0;
        for (Part part : parts) {
            for (Note note : part.notes) {
                characters = add(characters, note.copies);
            }
        }
        for (Map.Entry<Reference, Long> reference : referencesOutsideNotes.entrySet()) {
            long sizeOfCopy = add(CHARACTERS_AROUND_COPY, sizeOf(reference.getKey(), largestNotes));
            characters = add(characters, multiply(reference.getValue(), sizeOfCopy));
        }
        return characters;
    }

    private void resolve(@Nullable Map<Reference, Long> notesOfOtherKind) {
        for (Part part : parts) {
            Map<Reference, Long> loadedNotes = new HashMap<>();
            for (Note note : part.notes) {
                long copies = 0;
                for (Map.Entry<Reference, Long> reference : note.references.entrySet()) {
                    long sizeOfNote;
                    if (reference.getKey().endnote() == part.endnotes) {
                        sizeOfNote = sizeOf(reference.getKey(), loadedNotes);
                    } else {
                        sizeOfNote = notesOfOtherKind == null ? 0 : sizeOf(reference.getKey(), notesOfOtherKind);
                    }
                    long sizeOfCopy = add(CHARACTERS_AROUND_COPY, sizeOfNote);
                    copies = add(copies, multiply(reference.getValue(), sizeOfCopy));
                }
                note.copies = copies;
                note.size = add(note.characters, copies);
                long size = note.size;
                if (note.id != null) {
                    loadedNotes.merge(new Reference(part.endnotes, note.id), size, Math::max);
                }
                loadedNotes.merge(new Reference(part.endnotes, null), size, Math::max);
            }
        }
    }

    private Map<Reference, Long> largestNotes() {
        Map<Reference, Long> largestNotes = new HashMap<>();
        for (Part part : parts) {
            for (Note note : part.notes) {
                if (note.id != null) {
                    largestNotes.merge(new Reference(part.endnotes, note.id), note.size, Math::max);
                }
                largestNotes.merge(new Reference(part.endnotes, null), note.size, Math::max);
            }
        }
        return largestNotes;
    }

    /**
     * A reference with an ID that cannot be read could refer to any note, so it counts as the largest one.
     * The largest note of each kind is stored with the ID {@code null}.
     */
    private static long sizeOf(Reference reference, Map<Reference, Long> notes) {
        return notes.getOrDefault(reference, 0L);
    }

    private static @Nullable Integer id(XMLStreamReader reader) {
        // Apache POI finds a note only if its ID can be read
        return parseId(reader.getAttributeValue(WORDPROCESSING_NAMESPACE, "id"));
    }

    private static @Nullable Integer referencedId(XMLStreamReader reader) {
        String id = reader.getAttributeValue(WORDPROCESSING_NAMESPACE, "id");
        if (id == null) {
            return 0; // Apache POI looks for the note with the ID 0
        }
        return parseId(id);
    }

    private static @Nullable Integer parseId(@Nullable String id) {
        if (id == null) {
            return null;
        }
        try {
            return new BigInteger(id.trim()).intValue(); // the same as Apache POI
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private long add(long a, long b) {
        return Math.min(a + b, limit + 1);
    }

    private long multiply(long count, long size) {
        if (size != 0 && count > (limit + 1) / size) {
            return limit + 1;
        }
        return count * size;
    }

    private static final class Part {

        private final boolean endnotes;
        private final List<Note> notes = new ArrayList<>();

        private Part(boolean endnotes) {
            this.endnotes = endnotes;
        }
    }

    private static final class Note {

        private final @Nullable Integer id;
        private final Map<Reference, Long> references = new HashMap<>();
        private long characters;
        private long copies;
        private long size;

        private Note(@Nullable Integer id) {
            this.id = id;
        }
    }

    private record Reference(boolean endnote, @Nullable Integer id) {}
}
