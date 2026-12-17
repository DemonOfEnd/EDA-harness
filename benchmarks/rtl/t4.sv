// Eight bit accumulator machine with a separate instruction bus, single-cycle data RAM
// and 16-bit instruction words. PC counts instruction words and wraps after 256.
module top(input clk, input reset, input [127:0] stimulus, output [255:0] observed);
  reg [7:0] acc, pc;
  reg [7:0] ram [0:15];
  reg halted, fault;
  wire [7:0] op = stimulus[15:8], imm = stimulus[7:0];
  wire [7:0] data = ram[imm[3:0]];
  integer i;
  always @(posedge clk) begin
    if (reset) begin
      pc <= 0;
      acc <= 0;
      halted <= 0;
      fault <= 0;
      for (i=0; i<16; i=i+1) ram[i] <= 0;
    end else if (!halted && !fault) begin
      pc <= pc + 1;
      case (op)
        0: acc <= imm;
        1: acc <= acc + imm;
        2: acc <= acc - imm;
        3: acc <= acc ^ imm;
        4: ram[imm[3:0]] <= acc;
        5: acc <= data;
        6: acc <= acc + data;
        7: if (acc != 0) pc <= imm;
        8: pc <= imm;
        9: halted <= 1;
        10: acc <= {acc[6:0],acc[7]};
        default: fault <= 1;
      endcase
    end
  end
  assign observed = reset ? 0 : {fault, halted, data, acc, pc};
endmodule
