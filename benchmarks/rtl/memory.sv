// Four direct-mapped one-word lines over 64 bytes of RAM, write-through and
// write-allocate. The master holds the request for the refill cycle.
// 0x40 GPIO, 0x44 free-running timer, 0x48 timer compare, 0x4c interrupt status.
// The educational fabric decodes the low seven address bits.
module memory_system(
  input clk, input reset, input valid, input [31:0] address, input [31:0] wdata, input [3:0] wmask,
  output ready, output reg [31:0] rdata, output hit, output reg [31:0] gpio,
  output reg [31:0] timer, output irq
);
  reg [31:0] ram [0:15];
  reg [31:0] line [0:3];
  reg [1:0] tag [0:3];
  reg [3:0] present;
  reg [31:0] cmp;
  reg pending;
  reg [3:0] refill;
  wire [3:0] word = address[5:2];
  wire [1:0] slot = word[1:0];
  wire io = address[6];
  assign hit = valid && !io && present[slot] && tag[slot] == word[3:2];
  assign ready = valid && (io || hit || (pending && refill == word));
  assign irq = (cmp != 0) && (timer >= cmp);
  always @* begin
    rdata = 0;
    if (ready) begin
      if (io) begin
        case (word)
          0: rdata = gpio;
          1: rdata = timer;
          2: rdata = cmp;
          3: rdata = {31'b0,irq};
          default: rdata = 0;
        endcase
      end else rdata = hit ? line[slot] : ram[word];
    end
  end
  wire [31:0] mask = {{8{wmask[3]}},{8{wmask[2]}},{8{wmask[1]}},{8{wmask[0]}}};
  wire [31:0] merged = (rdata & ~mask) | (wdata & mask);
  integer i;
  always @(posedge clk) begin
    if (reset) begin
      gpio <= 0;
      timer <= 0;
      cmp <= 0;
      present <= 0;
      pending <= 0;
      refill <= 0;
      for (i=0; i<16; i=i+1) ram[i] <= 0;
      for (i=0; i<4; i=i+1) begin tag[i] <= 0; line[i] <= 0; end
    end else begin
      timer <= timer + 1;
      pending <= valid && !ready;
      if (valid && !ready) refill <= word;
      if (ready && !io) begin
        line[slot] <= merged;
        tag[slot] <= word[3:2];
        present[slot] <= 1;
        if (|wmask) ram[word] <= merged;
      end
      if (ready && io && |wmask) begin
        if (word == 0) gpio <= merged;
        if (word == 2) cmp <= merged;
      end
    end
  end
endmodule
