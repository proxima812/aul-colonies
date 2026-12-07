package net.aulcolonies.construction;

/** Ошибка формата или содержимого чертежа; сообщение указывает место ошибки. */
public final class BlueprintFormatException extends IllegalArgumentException {
    public BlueprintFormatException(String message) { super(message); }
}
