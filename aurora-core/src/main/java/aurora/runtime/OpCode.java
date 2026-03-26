package aurora.runtime;

/**
 * Defines the instruction set for the Aurora Virtual Machine (v3.0).
 * Opcodes are mapped to specific byte values as defined in the Bytecode Specification.
 */
public enum OpCode {
    // Stack Operations
    NOP(0x00),
    LOAD_CONST(0x01),
    POP(0x02),
    DUP(0x03),
    SWAP(0x04),

    // Arithmetic
    ADD(0x10),
    SUB(0x11),
    MUL(0x12),
    DIV(0x13),
    MOD(0x14),
    NEG(0x15),
    POW(0x16),

    // Bitwise
    BIT_AND(0x18),
    BIT_OR(0x19),
    BIT_XOR(0x1A),
    BIT_NOT(0x1B),
    SHL(0x1C),
    SHR(0x1D),
    USHR(0x1E),

    // Logical
    NOT(0x20),
    AND(0x21),
    OR(0x22),

    // Comparison
    EQUAL(0x28),
    NOT_EQUAL(0x29),
    GREATER(0x2A),
    GREATER_EQUAL(0x2B),
    LESS(0x2C),
    LESS_EQUAL(0x2D),

    // Literal Push
    TRUE(0x30),
    FALSE(0x31),
    NONE(0x32),

    // Variable Access
    GET_LOCAL(0x38),
    SET_LOCAL(0x39),
    GET_GLOBAL(0x3A),
    SET_GLOBAL(0x3B),
    GET_UPVALUE(0x3C),
    SET_UPVALUE(0x3D),
    CAPTURE(0x3E),

    // Control Flow
    JUMP(0x40),
    JUMP_IF_FALSE(0x41),
    JUMP_IF_TRUE(0x42),
    JUMP_IF_NULL(0x43),
    JUMP_IF_NOT_NULL(0x44),

    // Function Calls & Coroutines
    CALL(0x48),
    CALL_VARARG(0x49),
    RETURN(0x4A),
    TAIL_CALL(0x4B),
    YIELD(0x4C),
    RESUME(0x4D),

    // Objects
    NEW(0x50),
    GET_PROPERTY(0x51),
    SET_PROPERTY(0x52),
    INVOKE(0x53),
    SUPER_INVOKE(0x54),
    SUPER_GET_PROPERTY(0x55),
    SUPER_SET_PROPERTY(0x56),

    // Type Operations
    IS(0x58),
    AS(0x59),
    SPECIALIZE(0x5A),

    // Arrays & Collections
    NEW_ARRAY(0x60),
    GET_INDEX(0x61),
    SET_INDEX(0x62),
    ARRAY_PUSH(0x63),
    ARRAY_LEN(0x64),

    // Strings
    INTERP(0x68),

    // Exception Handling
    TRY(0x70),
    END_TRY(0x71),
    THROW(0x72),

    // Concurrency
    SPAWN_THREAD(0x78),

    // Iterators
    ITER_HAS_NEXT(0x80),
    ITER_NEXT(0x81),

    // Modules
    IMPORT(0x88),

    // Misc
    HALT(0xFF);

    private final int code;

    OpCode(int code) {
        this.code = code;
    }

    public int getCode() {
        return code;
    }

    public byte asByte() {
        return (byte) code;
    }

    private static final OpCode[] LOOKUP = new OpCode[256];

    static {
        for (OpCode op : values()) {
            if (op.code >= 0 && op.code < 256) {
                LOOKUP[op.code] = op;
            }
        }
    }

    public static OpCode fromByte(byte b) {
        OpCode op = LOOKUP[b & 0xFF];
        return op != null ? op : NOP;
    }
}