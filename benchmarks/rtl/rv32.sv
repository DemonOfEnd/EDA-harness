// RV32I with separate instruction and little-endian data ports.
// A request is held until ready. The execution environment halts on a trap.
// All memory effects are ordered, so FENCE needs no additional bus transaction.
module rv32(
  input clk, input reset, input [31:0] insn, input [31:0] rdata, input ready,
  output reg [31:0] pc, output valid, output [31:0] address, output [31:0] wdata,
  output [3:0] wmask, output trap, output retire, output [4:0] rd, output [31:0] wb
);
  reg [31:0] regs [0:31];
  reg halted;
  wire [4:0] dest = insn[11:7];
  wire [2:0] f3 = insn[14:12];
  wire [6:0] f7 = insn[31:25];
  wire [31:0] a = regs[insn[19:15]], b = regs[insn[24:20]];
  wire [31:0] imm_i = {{20{insn[31]}},insn[31:20]};
  wire [31:0] imm_s = {{20{insn[31]}},insn[31:25],insn[11:7]};
  wire [31:0] imm_b = {{19{insn[31]}},insn[31],insn[7],insn[30:25],insn[11:8],1'b0};
  wire [31:0] imm_u = {insn[31:12],12'b0};
  wire [31:0] imm_j = {{11{insn[31]}},insn[31],insn[19:12],insn[20],insn[30:21],1'b0};
  wire [31:0] ea = a + ((insn[6:0] == 7'h23) ? imm_s : imm_i);
  wire [4:0] shift = {ea[1:0],3'b0};
  wire [31:0] load_data = rdata >> shift;
  reg [31:0] result, next_pc, data;
  reg [3:0] lanes;
  reg write_reg, branch_taken, access, bad;
  always @* begin
    result = 0;
    next_pc = pc+4;
    data = 0;
    lanes = 0;
    write_reg = 1;
    branch_taken = 0;
    access = 0;
    bad = 0;
    case (insn[6:0])
      7'h37: result = imm_u;
      7'h17: result = pc + imm_u;
      7'h6f: begin result = pc+4; next_pc = pc+imm_j; end
      7'h67: begin
        result = pc+4;
        next_pc = (a+imm_i) & 32'hfffffffe;
        bad = f3 != 0;
      end
      7'h63: begin
        write_reg = 0;
        case (f3)
          0: branch_taken = a == b;
          1: branch_taken = a != b;
          4: branch_taken = $signed(a) < $signed(b);
          5: branch_taken = $signed(a) >= $signed(b);
          6: branch_taken = a < b;
          7: branch_taken = a >= b;
          default: bad = 1;
        endcase
        if (branch_taken) next_pc = pc+imm_b;
      end
      7'h03: begin
        access = 1;
        case (f3)
          0: result = {{24{load_data[7]}},load_data[7:0]};
          1: begin result = {{16{load_data[15]}},load_data[15:0]}; bad = ea[0]; end
          2: begin result = load_data; bad = |ea[1:0]; end
          4: result = {24'b0,load_data[7:0]};
          5: begin result = {16'b0,load_data[15:0]}; bad = ea[0]; end
          default: bad = 1;
        endcase
      end
      7'h23: begin
        access = 1;
        write_reg = 0;
        case (f3)
          0: begin data = {24'b0,b[7:0]} << shift; lanes = 4'b0001 << ea[1:0]; end
          1: begin data = {16'b0,b[15:0]} << shift; lanes = 4'b0011 << ea[1:0]; bad = ea[0]; end
          2: begin data = b; lanes = 4'b1111; bad = |ea[1:0]; end
          default: bad = 1;
        endcase
      end
      7'h13: begin
        case (f3)
          0: result = a + imm_i;
          1: begin result = a << imm_i[4:0]; bad = f7 != 0; end
          2: result = $signed(a) < $signed(imm_i);
          3: result = a < imm_i;
          4: result = a ^ imm_i;
          5: begin
            if (f7 == 0) result = a >> imm_i[4:0];
            else if (f7 == 7'h20) result = $signed(a) >>> imm_i[4:0];
            else bad = 1;
          end
          6: result = a | imm_i;
          7: result = a & imm_i;
        endcase
      end
      7'h33: begin
        case ({f7,f3})
          10'h000: result = a+b;
          10'h100: result = a-b;
          10'h001: result = a << b[4:0];
          10'h002: result = $signed(a) < $signed(b);
          10'h003: result = a < b;
          10'h004: result = a ^ b;
          10'h005: result = a >> b[4:0];
          10'h105: result = $signed(a) >>> b[4:0];
          10'h006: result = a | b;
          10'h007: result = a & b;
          default: bad = 1;
        endcase
      end
      7'h0f: begin write_reg = 0; bad = f3 != 0; end
      // ECALL, EBREAK, illegal encodings and unsupported extensions trap.
      default: bad = 1;
    endcase
  end
  assign trap = !reset && (halted || bad || |next_pc[1:0]);
  assign valid = !reset && !trap && access;
  assign address = valid ? ea : 0;
  assign wmask = valid ? lanes : 0;
  assign wdata = valid ? data : 0;
  assign retire = !reset && !trap && (!access || ready);
  assign rd = (retire && write_reg) ? dest : 0;
  assign wb = (rd != 0) ? result : 0;
  integer i;
  always @(posedge clk) begin
    if (reset) begin
      pc <= 0;
      halted <= 0;
      for (i=0; i<32; i=i+1) regs[i] <= 0;
    end else if (trap) halted <= 1;
    else if (retire) begin
      pc <= next_pc;
      if (rd != 0) regs[rd] <= wb;
    end
  end
endmodule
